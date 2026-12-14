# Open project: Android-only demo

Install the debug build from `android/`, then start the demo on your device:

```sh
./gradlew :app:installDebug
adb shell am start -n dev.lhrb.app.glowkin/.ProjectPickerDemoActivity
```

- **Agents → Open project → sample-app → tools → Open** returns to the Agents list with a synthetic `Pi · tools` row.
- **Terminals** has no Open project button.
- **unreadable** shows a listing error and Retry. **rejected-launch** and **uncertain-launch** show launch errors. After an uncertain launch, Open stays disabled in that picker.

The demo never connects to a bridge or starts Pi. In the regular app, Open project remains disabled until the real bridge integration exists.
