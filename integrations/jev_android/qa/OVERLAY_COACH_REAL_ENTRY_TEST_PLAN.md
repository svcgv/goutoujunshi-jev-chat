# Floating quick-action acceptance

Target: API 35, `goutou_overlay_api35`, serial `emulator-5564`.

## Setup

1. Start `qa/mock_openai_server.py --port 8765`.
2. Install the app and the independent `qa/chat_harness` test chat.
3. Enable the disguised accessibility service, overlay permission and test model routes.
4. Launch `com.tencent.mm/com.jev.qa.chat.MainActivity`; use only the bubble and the normal app UI.

## Required checks

| Check | Pass condition |
| --- | --- |
| Reply/Open/End entry | Each menu item opens an in-overlay goal editor. |
| Foreground app | `mFocusedApp` remains the chat harness after every click. |
| No full screen | `dumpsys activity activities` never contains `CoachActivity`. |
| Input | The goal field is editable and retains the entered goal in the panel. |
| Loading | A panel-owned loading state appears before the result. |
| Result | Candidate text and consultation render in the same panel. |
| Copy | Tapping copy shows `已复制` and the clipboard preview contains the candidate. |
| Fill | The chat composer contains the candidate and no message is sent. |
| Cancel | Loading stops and a late result does not reopen the panel. |
| Back | Header back and Android back return to the menu or close intentionally. |
| Close | X dismisses the panel and cancels in-flight work. |
| No model | The missing-route error renders inside the panel with settings/retry controls. |
| Send decision | Message count is unchanged after every action until the user presses send. |
| Consultation boundary | Only `问军师` may open `CoachActivity`. |

## Current result

The three actions open and complete inside the panel on API 35. Chat remains foreground and no `CoachActivity` appears. Copy and no-model errors pass. Fill and stale cancelled loading state remain failing checks; see the evidence report.
