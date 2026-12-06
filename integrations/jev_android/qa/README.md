# Android QA Harness

These helpers are for the isolated `nas_music_test` API 35 arm64 AVD. They do not
read or export WeChat data and they do not change application business code.

1. Push synthetic ChatLab fixtures: `./qa/prepare_emulator_fixtures.sh emulator-5564`
2. Start the deterministic online test service: `python3 qa/mock_openai_server.py --port 8765`
3. After all Kotlin modules compile: `./qa/build_and_dist.sh`
4. For the memory undo UI check, run `./qa/seed_memory_fixture.sh emulator-5564`.
5. For the multi-object comparison check, run `./qa/seed_contacts_fixture.sh emulator-5564`.

For UTF-8 text entry that `adb shell input text` cannot send, build and install the
debug-only clipboard helper:

```sh
./gradlew -p qa/android_clipboard_helper assembleDebug
adb -s emulator-5564 install -r qa/android_clipboard_helper/app/build/outputs/apk/debug/app-debug.apk
adb -s emulator-5564 shell am broadcast -a com.jev.qa.clipboard.SET --es text '我：你好'
```

The dist script runs unit tests and `assembleDebug`, refuses to overwrite an
existing APK, and writes a matching `.sha256` file. A dirty worktree is marked in
the filename so a preview artifact cannot be mistaken for a release.
