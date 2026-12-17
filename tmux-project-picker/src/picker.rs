use std::{
    cmp::Reverse,
    collections::BTreeMap,
    ffi::OsString,
    path::{Component, Path, PathBuf},
};

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) struct Target {
    pub window: u32,
    pub pane: u32,
}

pub(crate) struct Pane {
    pub target: Target,
    pub window_index: u32,
    pub pane_index: u32,
    pub window_name: String,
    pub window_flags: String,
    pub window_panes: u32,
    pub cwd: PathBuf,
    pub label: String,
    pub agent: bool,
    pub state: Option<&'static str>,
    pub unread: bool,
    pub topic: String,
    pub active: bool,
    pub visit: i128,
}

pub(crate) struct Group {
    pub project: Option<OsString>,
    pub panes: Vec<Pane>,
}

impl Group {
    pub fn label(&self) -> std::borrow::Cow<'_, str> {
        match &self.project {
            Some(name) => name.to_string_lossy(),
            None => "Outside ~/workspace".into(),
        }
    }
}

#[derive(Clone, Copy)]
pub(crate) enum Direction {
    Next,
    Previous,
}

pub(crate) struct Picker {
    groups: Vec<Group>,
    selection: Option<(usize, usize)>,
}

impl Picker {
    pub fn new(panes: Vec<Pane>, workspace: &Path, opening_pane: u32) -> Self {
        let mut projects = BTreeMap::<_, Vec<_>>::new();
        let mut other = Vec::new();
        for pane in panes {
            let project =
                pane.cwd.strip_prefix(workspace).ok().and_then(|relative| {
                    match relative.components().next() {
                        Some(Component::Normal(project)) => Some(project.to_owned()),
                        _ => None,
                    }
                });
            if let Some(project) = project {
                projects.entry(project).or_default().push(pane);
            } else {
                other.push(pane);
            }
        }
        let mut groups: Vec<_> = projects
            .into_iter()
            .map(|(project, panes)| Group {
                project: Some(project),
                panes,
            })
            .collect();
        if !other.is_empty() {
            groups.push(Group {
                project: None,
                panes: other,
            });
        }
        for group in &mut groups {
            group
                .panes
                .sort_by_key(|pane| (pane.window_index, pane.pane_index));
        }
        let selection = groups
            .iter()
            .enumerate()
            .find_map(|(group, value)| {
                value
                    .panes
                    .iter()
                    .position(|pane| pane.target.pane == opening_pane)
                    .map(|row| (group, row))
            })
            .or_else(|| (!groups.is_empty()).then_some((0, 0)));
        Self { groups, selection }
    }

    pub fn groups(&self) -> &[Group] {
        &self.groups
    }

    pub fn selection(&self) -> Option<(usize, usize)> {
        self.selection
    }

    pub fn target(&self) -> Option<Target> {
        let (group, row) = self.selection?;
        Some(self.groups[group].panes[row].target)
    }

    pub fn move_pane(&mut self, direction: Direction) {
        let Some((group, row)) = self.selection else {
            return;
        };
        let next = match direction {
            Direction::Next if row + 1 < self.groups[group].panes.len() => (group, row + 1),
            Direction::Next if group + 1 < self.groups.len() => (group + 1, 0),
            Direction::Previous if row > 0 => (group, row - 1),
            Direction::Previous if group > 0 => (group - 1, self.groups[group - 1].panes.len() - 1),
            _ => (group, row),
        };
        self.selection = Some(next);
    }

    pub fn move_project(&mut self, direction: Direction) {
        if self.groups.len() < 2 {
            return;
        }
        let Some((group, _)) = self.selection else {
            return;
        };
        let group = match direction {
            Direction::Next => (group + 1) % self.groups.len(),
            Direction::Previous => group.checked_sub(1).unwrap_or(self.groups.len() - 1),
        };
        self.selection = self.groups[group]
            .panes
            .iter()
            .enumerate()
            .max_by_key(|(row, pane)| (pane.visit, pane.active, Reverse(*row)))
            .map(|(row, _)| (group, row));
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const WORKSPACE: &str = "/home/user/workspace";

    fn pane(id: u32, cwd: &str, agent: bool, active: bool, visit: i128) -> Pane {
        Pane {
            target: Target {
                window: id / 10,
                pane: id,
            },
            window_index: id / 10,
            pane_index: id % 10,
            window_name: String::new(),
            window_flags: String::new(),
            window_panes: 1,
            cwd: cwd.into(),
            label: String::new(),
            agent,
            state: None,
            unread: false,
            topic: String::new(),
            active,
            visit,
        }
    }

    #[test]
    fn groups_nested_panes_and_moves_in_display_order_from_opening_pane() {
        let panes = vec![
            pane(7, "/home/user/workspace-other/a", false, false, 0),
            pane(31, "/home/user/workspace/b", false, true, 0),
            pane(22, "/home/user/workspace/b", false, false, 0),
            pane(21, "/home/user/workspace/a/sub", true, false, 0),
            pane(11, "/home/user/workspace/a", false, true, 0),
            pane(4, WORKSPACE, false, true, 0),
            pane(20, "/home/user/workspace/a", false, true, 0),
        ];
        let mut picker = Picker::new(panes, Path::new(WORKSPACE), 11);
        assert_eq!(
            picker.groups().iter().map(Group::label).collect::<Vec<_>>(),
            ["a", "b", "Outside ~/workspace"]
        );
        assert_eq!(picker.target().unwrap().pane, 11);
        picker.move_pane(Direction::Previous);
        assert_eq!(picker.target().unwrap().pane, 11);
        for expected in [20, 21, 22, 31, 4, 7, 7] {
            picker.move_pane(Direction::Next);
            assert_eq!(picker.target().unwrap().pane, expected);
        }
    }

    #[test]
    fn project_jumps_wrap_and_prefer_visit_then_active_then_first_row() {
        let panes = vec![
            pane(0, "/home/user/workspace/a", true, false, 11),
            pane(1, "/home/user/workspace/a", false, true, 11),
            pane(10, "/home/user/workspace/a", false, true, 11),
            pane(20, "/home/user/workspace/b", true, true, 9),
            pane(21, "/home/user/workspace/b", false, false, 10),
            pane(30, "/tmp", true, false, 0),
            pane(31, "/tmp", false, false, 0),
        ];
        let mut picker = Picker::new(panes, Path::new(WORKSPACE), 0);
        for expected in [21, 30, 1] {
            picker.move_project(Direction::Next);
            assert_eq!(picker.target().unwrap().pane, expected);
        }
        picker.move_project(Direction::Previous);
        assert_eq!(picker.target().unwrap().pane, 30);
    }

    #[test]
    fn project_jump_does_not_change_selection_with_one_group() {
        let panes = vec![
            pane(0, "/tmp", false, false, 0),
            pane(1, "/tmp", false, true, 4),
        ];
        let mut picker = Picker::new(panes, Path::new(WORKSPACE), 0);
        picker.move_project(Direction::Next);
        picker.move_project(Direction::Previous);
        assert_eq!(picker.target().unwrap().pane, 0);
    }
}
