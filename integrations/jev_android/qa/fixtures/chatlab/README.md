# ChatLab QA Fixtures

These files are synthetic test data for the Android emulator and do not contain real chat records.

- `multi_member_group.json` exercises group import, two different same-display-name members, aliases,
  non-text placeholders, and a resolved reply reference.
- `multi_member_group.jsonl` exercises the streamed JSONL path with header, member, and message records.
- `mixed_conversation.json` has the same display name but a different `groupId`; selecting it together
  with the first file must surface `MIXED_CONVERSATION` and must not merge the sessions.

Push all files with:

```sh
./qa/prepare_emulator_fixtures.sh emulator-5564
```

The files will appear under `/sdcard/Download/goutoujunshi-qa`.
