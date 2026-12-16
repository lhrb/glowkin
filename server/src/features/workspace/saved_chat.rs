use std::{
    collections::{HashMap, HashSet},
    path::{Path, PathBuf},
    sync::{Arc, Mutex},
    time::{Duration, Instant},
};

use futures_util::{StreamExt, stream};
use sha2::{Digest, Sha256};
use tokio::time::timeout;
use uuid::Uuid;

use super::{
    PaneTarget, PiChatError, PiInstanceId, Target, Tmux,
    pi_chat::{active_instance, is_hex_token},
    pi_chat_socket,
    saved_session_store::{SavedSessionStore, canonical_file, directory},
};

const LIST_LIMIT: usize = 200;
const KEY_HISTORY_LIMIT: usize = 8192;
const OPERATION_LIMIT: usize = 4096;
const REGISTRATION_GRACE: Duration = Duration::from_secs(5);
const PROBE_BUDGET: Duration = Duration::from_millis(750);

#[derive(Clone, Debug, PartialEq, Eq, Hash)]
pub(crate) struct SavedChatKey(String);

impl SavedChatKey {
    pub(crate) fn new(value: String) -> Option<Self> {
        let (left, right) = value.split_at_checked(32)?;
        (is_hex_token(left) && is_hex_token(right)).then_some(Self(value))
    }

    pub(crate) fn as_str(&self) -> &str {
        &self.0
    }
}

#[derive(Clone, PartialEq, Eq, Hash)]
pub(crate) struct SavedOperationId(String);

impl SavedOperationId {
    pub(crate) fn new(value: String) -> Option<Self> {
        is_hex_token(&value).then_some(Self(value))
    }
}

#[derive(Clone, PartialEq, Eq)]
pub(crate) struct SavedPiTarget {
    pub(crate) pane: PaneTarget,
    pub(crate) instance_id: String,
}

#[derive(Clone, PartialEq, Eq)]
pub(crate) enum SavedChatScope {
    AllProjects,
    ThisFolder(SavedPiTarget),
}

#[derive(Clone, Copy, Debug)]
pub(crate) enum SavedChatError {
    Forbidden,
    NotFound,
    Conflict,
    Gone,
    Unavailable,
}

pub(crate) enum SavedChatOutcome {
    Verified(SavedPiTarget),
    Pending,
    Uncertain,
}

pub(crate) struct SavedChatList {
    pub(crate) sessions: Vec<SavedChatEntry>,
    pub(crate) folder: Option<PathBuf>,
}

pub(crate) struct SavedChatEntry {
    pub(crate) key: SavedChatKey,
    pub(crate) name: String,
    pub(crate) preview: String,
    pub(crate) cwd: PathBuf,
    pub(crate) last_activity: String,
    pub(crate) open: bool,
}

pub(super) struct SavedSession {
    pub identity: SavedSessionIdentity,
    pub cwd: Option<PathBuf>,
    pub name: String,
    pub preview: String,
    pub last_activity: String,
}

#[derive(Clone, PartialEq, Eq, Hash)]
pub(super) struct SavedSessionIdentity {
    pub id: String,
    pub file: PathBuf,
}

struct Operation {
    key: SavedChatKey,
    scope: SavedChatScope,
    identity: SavedSessionIdentity,
    cwd: PathBuf,
    phase: Mutex<Phase>,
}

#[derive(Clone)]
enum Phase {
    Dispatching,
    Reconciling {
        pane: PaneTarget,
        previous: Option<String>,
        pending_until: Option<Instant>,
    },
    Uncertain,
    Verified(SavedPiTarget),
    Rejected(SavedChatError),
}

struct ActiveIdentity {
    id: String,
    file: Option<PathBuf>,
    cwd: Option<PathBuf>,
}

struct LiveSessions {
    session: Target,
    registrations: Vec<(SavedPiTarget, ActiveIdentity)>,
    complete: bool,
}

#[derive(Default)]
struct Ledger {
    operations: HashMap<SavedOperationId, Arc<Operation>>,
    issued: HashMap<SavedChatKey, Option<PathBuf>>,
}

pub(crate) struct SavedChats {
    tmux: Arc<Tmux>,
    root: Option<PathBuf>,
    key_seed: Uuid,
    ledger: Mutex<Ledger>,
    store: SavedSessionStore,
}

impl SavedChats {
    pub(crate) fn new(tmux: Arc<Tmux>, root: Option<PathBuf>) -> Self {
        Self {
            tmux,
            root,
            key_seed: Uuid::new_v4(),
            ledger: Mutex::default(),
            store: SavedSessionStore::new(),
        }
    }

    pub(crate) fn resolve_root(path: &Path) -> std::io::Result<PathBuf> {
        directory(&path.canonicalize()?)
    }

    pub(crate) async fn list(
        &self,
        scope: SavedChatScope,
    ) -> Result<SavedChatList, SavedChatError> {
        let folder = self.folder(&scope).await?;
        let mut rows = self.store.discover().await?;
        let open: HashSet<_> = self
            .open_sessions()
            .await
            .ok()
            .into_iter()
            .flat_map(|live| live.registrations)
            .filter_map(|(_, observed)| {
                Some((
                    SavedSessionIdentity {
                        id: observed.id,
                        file: observed.file?,
                    },
                    observed.cwd?,
                ))
            })
            .collect();
        rows.sort_by(|a, b| b.last_activity.cmp(&a.last_activity));
        let mut seen = HashSet::new();
        let sessions: Vec<_> = rows
            .into_iter()
            .filter_map(|row| {
                let cwd = row
                    .cwd
                    .filter(|cwd| self.in_scope(cwd, folder.as_deref()))?;
                if !seen.insert(row.identity.clone()) {
                    return None;
                }
                Some(SavedChatEntry {
                    key: self.key(&row.identity, &cwd, folder.as_deref()),
                    open: open.contains(&(row.identity, cwd.clone())),
                    cwd,
                    name: row.name,
                    preview: row.preview,
                    last_activity: row.last_activity,
                })
            })
            .take(LIST_LIMIT)
            .collect();
        let mut ledger = self.ledger.lock().unwrap();
        for entry in &sessions {
            if ledger.issued.len() >= KEY_HISTORY_LIMIT {
                // Current keys are rederived from discovery. History only distinguishes
                // a recently listed, now vanished session from an unknown key.
                ledger.issued.clear();
            }
            ledger.issued.insert(entry.key.clone(), folder.clone());
        }
        Ok(SavedChatList { sessions, folder })
    }

    pub(crate) async fn resume(
        self: &Arc<Self>,
        scope: SavedChatScope,
        key: SavedChatKey,
        operation_id: SavedOperationId,
        allow_switch: bool,
    ) -> Result<SavedChatOutcome, SavedChatError> {
        let existing = self
            .ledger
            .lock()
            .unwrap()
            .operations
            .get(&operation_id)
            .cloned();
        if let Some(operation) = existing {
            Self::check_replay(&operation, &scope, &key)?;
            return self.reconcile(&operation).await;
        }

        let folder = self.folder(&scope).await?;
        let row = self.store.discover().await?.into_iter().find(|row| {
            row.cwd.as_deref().is_some_and(|cwd| {
                self.in_scope(cwd, folder.as_deref())
                    && self.key(&row.identity, cwd, folder.as_deref()) == key
            })
        });
        let row = row.ok_or_else(|| {
            if self.ledger.lock().unwrap().issued.get(&key) == Some(&folder) {
                SavedChatError::Gone
            } else {
                SavedChatError::NotFound
            }
        })?;
        let cwd = row.cwd.unwrap();
        let (operation, admitted) = {
            let mut ledger = self.ledger.lock().unwrap();
            if let Some(operation) = ledger.operations.get(&operation_id) {
                Self::check_replay(operation, &scope, &key)?;
                (Arc::clone(operation), false)
            } else {
                if ledger.operations.len() >= OPERATION_LIMIT {
                    return Err(SavedChatError::Unavailable);
                }
                if ledger.operations.values().any(|op| {
                    (op.identity.id == row.identity.id || op.identity.file == row.identity.file)
                        && !matches!(
                            *op.phase.lock().unwrap(),
                            Phase::Verified(_) | Phase::Rejected(_)
                        )
                }) {
                    return Err(SavedChatError::Conflict);
                }
                let operation = Arc::new(Operation {
                    scope,
                    key,
                    identity: row.identity,
                    cwd,
                    phase: Mutex::new(Phase::Dispatching),
                });
                ledger
                    .operations
                    .insert(operation_id, Arc::clone(&operation));
                (operation, true)
            }
        };
        if admitted {
            // HTTP cancellation must not erase the guard or cancel reconciliation of
            // a dispatch that may already have reached Pi or tmux.
            let workflow = Arc::clone(self);
            let op = Arc::clone(&operation);
            let mut task = tokio::spawn(async move {
                let phase = workflow
                    .dispatch(&op, allow_switch)
                    .await
                    .unwrap_or_else(Phase::Rejected);
                *op.phase.lock().unwrap() = phase;
            });
            if timeout(Duration::from_secs(2), &mut task).await.is_err() {
                return Ok(SavedChatOutcome::Pending);
            }
        }
        self.reconcile(&operation).await
    }

    pub(crate) async fn outcome(
        &self,
        id: SavedOperationId,
    ) -> Result<SavedChatOutcome, SavedChatError> {
        let operation = self
            .ledger
            .lock()
            .unwrap()
            .operations
            .get(&id)
            .cloned()
            .ok_or(SavedChatError::NotFound)?;
        self.reconcile(&operation).await
    }

    fn check_replay(
        op: &Operation,
        scope: &SavedChatScope,
        key: &SavedChatKey,
    ) -> Result<(), SavedChatError> {
        if &op.scope == scope && &op.key == key {
            Ok(())
        } else {
            Err(SavedChatError::Conflict)
        }
    }

    async fn dispatch(&self, op: &Operation, allow_switch: bool) -> Result<Phase, SavedChatError> {
        let live = self.open_sessions().await?;
        if matches!(&op.scope, SavedChatScope::ThisFolder(_))
            && self.folder(&op.scope).await?.as_deref() != Some(&op.cwd)
        {
            return Err(SavedChatError::Conflict);
        }
        let cwd = op.cwd.clone();
        let file = op.identity.file.clone();
        let paths_current = self
            .store
            .check(move || {
                directory(&cwd).as_ref().ok() == Some(&cwd)
                    && canonical_file(&file).as_ref().ok() == Some(&file)
            })
            .await?;
        if !paths_current {
            return Err(SavedChatError::Gone);
        }
        let mut existing = None;
        for (target, observed) in live.registrations {
            if !matches_session(&observed, &op.identity) {
                continue;
            }
            if !matches_cwd(&observed, &op.cwd) || existing.replace(target).is_some() {
                return Err(SavedChatError::Conflict);
            }
        }
        if let Some(target) = existing {
            return Ok(Phase::Verified(target));
        }
        if matches!(&op.scope, SavedChatScope::ThisFolder(_)) && !allow_switch {
            return Err(SavedChatError::Forbidden);
        }
        if !live.complete {
            // An unverified active registration may already hold this session.
            return Err(SavedChatError::Unavailable);
        }
        let pending_until = || Some(Instant::now() + REGISTRATION_GRACE);
        match &op.scope {
            SavedChatScope::AllProjects => {
                match self
                    .tmux
                    .launch_saved_pi(live.session, &op.cwd, &op.identity.file)
                    .await?
                {
                    Some(pane) => Ok(Phase::Reconciling {
                        pane,
                        previous: None,
                        pending_until: pending_until(),
                    }),
                    None => Ok(Phase::Uncertain),
                }
            }
            SavedChatScope::ThisFolder(source) => {
                let instance =
                    PiInstanceId::new(&source.instance_id).ok_or(SavedChatError::Conflict)?;
                let result = pi_chat_socket::resume_saved_session(
                    &source.pane,
                    instance,
                    &op.identity.id,
                    op.identity.file.to_str().unwrap(),
                )
                .await;
                let pending_until = match result {
                    Ok(()) => pending_until(),
                    Err(PiChatError::Uncertain) => None,
                    Err(error) => return Err(chat_error(error)),
                };
                Ok(Phase::Reconciling {
                    pane: source.pane,
                    previous: Some(source.instance_id.clone()),
                    pending_until,
                })
            }
        }
    }

    async fn reconcile(&self, op: &Operation) -> Result<SavedChatOutcome, SavedChatError> {
        let phase = op.phase.lock().unwrap().clone();
        match phase {
            Phase::Dispatching => Ok(SavedChatOutcome::Pending),
            Phase::Uncertain => Ok(SavedChatOutcome::Uncertain),
            Phase::Rejected(error) => Err(error),
            Phase::Verified(target) => self.verify_target(op, target).await,
            Phase::Reconciling {
                pane,
                previous,
                pending_until,
            } => {
                let verified = match timeout(PROBE_BUDGET, self.identity(pane, None)).await {
                    Ok(Ok((target, observed)))
                        if previous.as_ref() != Some(&target.instance_id)
                            && matches_session(&observed, &op.identity)
                            && matches_cwd(&observed, &op.cwd) =>
                    {
                        Some(target)
                    }
                    _ => None,
                };
                let already_verified = {
                    let mut phase = op.phase.lock().unwrap();
                    if let Phase::Verified(target) = &*phase {
                        Some(target.clone())
                    } else if let Some(target) = verified {
                        *phase = Phase::Verified(target.clone());
                        return Ok(SavedChatOutcome::Verified(target));
                    } else {
                        None
                    }
                };
                if let Some(target) = already_verified {
                    return self.verify_target(op, target).await;
                }
                Ok(
                    if pending_until.is_some_and(|until| Instant::now() < until) {
                        SavedChatOutcome::Pending
                    } else {
                        SavedChatOutcome::Uncertain
                    },
                )
            }
        }
    }

    async fn verify_target(
        &self,
        op: &Operation,
        target: SavedPiTarget,
    ) -> Result<SavedChatOutcome, SavedChatError> {
        let result = timeout(
            PROBE_BUDGET,
            self.identity(target.pane, Some(&target.instance_id)),
        )
        .await;
        match result {
            Ok(Ok((_, observed)))
                if matches_session(&observed, &op.identity) && matches_cwd(&observed, &op.cwd) =>
            {
                Ok(SavedChatOutcome::Verified(target))
            }
            Ok(Err(SavedChatError::Unavailable)) | Err(_) => Ok(SavedChatOutcome::Uncertain),
            _ => Err(SavedChatError::Gone),
        }
    }

    async fn folder(&self, scope: &SavedChatScope) -> Result<Option<PathBuf>, SavedChatError> {
        let SavedChatScope::ThisFolder(source) = scope else {
            return Ok(None);
        };
        let (_, identity) = self
            .identity(source.pane, Some(&source.instance_id))
            .await?;
        let cwd = identity.cwd.ok_or(SavedChatError::Gone)?;
        if !self.in_scope(&cwd, None) {
            return Err(SavedChatError::Forbidden);
        }
        Ok(Some(cwd))
    }

    async fn identity(
        &self,
        pane: PaneTarget,
        expected: Option<&str>,
    ) -> Result<(SavedPiTarget, ActiveIdentity), SavedChatError> {
        let expected = expected
            .map(|id| PiInstanceId::new(id).ok_or(SavedChatError::Conflict))
            .transpose()?;
        let marker = self.tmux.pi_chat_marker(&pane).await.map_err(chat_error)?;
        let instance = active_instance(marker.as_deref(), expected).map_err(chat_error)?;
        let identity = pi_chat_socket::saved_session_identity(&pane, instance)
            .await
            .map_err(chat_error)?;
        let identity = self
            .store
            .check(move || ActiveIdentity {
                id: identity.id,
                file: identity
                    .file
                    .as_deref()
                    .and_then(|path| canonical_file(path).ok()),
                cwd: directory(&identity.cwd).ok(),
            })
            .await?;
        Ok((
            SavedPiTarget {
                pane,
                instance_id: instance.as_str().to_owned(),
            },
            identity,
        ))
    }

    async fn open_sessions(&self) -> Result<LiveSessions, SavedChatError> {
        let (session, candidates) = self.tmux.saved_chat_candidates().await?;
        let mut probes = stream::iter(candidates)
            .map(|pane| self.identity(pane, None))
            .buffer_unordered(4);
        let mut registrations = Vec::new();
        let mut verified_all = true;
        let complete = timeout(PROBE_BUDGET, async {
            while let Some(result) = probes.next().await {
                match result {
                    Ok(registration) => registrations.push(registration),
                    Err(_) => verified_all = false,
                }
            }
        })
        .await
        .is_ok()
            && verified_all;
        Ok(LiveSessions {
            session,
            registrations,
            complete,
        })
    }

    fn in_scope(&self, cwd: &Path, folder: Option<&Path>) -> bool {
        self.root.as_ref().is_none_or(|root| cwd.starts_with(root))
            && folder.is_none_or(|folder| cwd == folder)
    }

    fn key(
        &self,
        identity: &SavedSessionIdentity,
        cwd: &Path,
        folder: Option<&Path>,
    ) -> SavedChatKey {
        let mut hash = Sha256::new();
        hash.update(self.key_seed.as_bytes());
        for field in [
            folder.map_or(&[][..], |p| p.as_os_str().as_encoded_bytes()),
            identity.id.as_bytes(),
            identity.file.as_os_str().as_encoded_bytes(),
            cwd.as_os_str().as_encoded_bytes(),
        ] {
            hash.update(field.len().to_le_bytes());
            hash.update(field);
        }
        SavedChatKey(format!("{:x}", hash.finalize()))
    }
}

fn matches_session(observed: &ActiveIdentity, identity: &SavedSessionIdentity) -> bool {
    observed.id == identity.id && observed.file.as_ref() == Some(&identity.file)
}

fn matches_cwd(observed: &ActiveIdentity, cwd: &Path) -> bool {
    observed.cwd.as_deref() == Some(cwd)
}

fn chat_error(error: PiChatError) -> SavedChatError {
    match error {
        PiChatError::Unsupported => SavedChatError::NotFound,
        PiChatError::Exited => SavedChatError::Gone,
        PiChatError::Conflict => SavedChatError::Conflict,
        PiChatError::Uncertain => SavedChatError::Unavailable,
    }
}
