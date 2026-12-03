# LAVA verification

The debug APK was built, installed over the existing ISHA package, and launched on a LAVA LEX402 running Android 12. All 24 JVM unit tests passed.

| Check | Observation |
|---|---|
| Existing installed build, battery command | Android UI capture did not reach idle. No baseline score recorded. |
| Updated debug build, Hindi text battery command | Passed. The normal ISHA composer returned 96%, matching Android's battery service. |
| Wake word and live microphone | Physical acoustic and repeated wake tests remain unmeasured. |
| Reminders and morning briefing | Scheduler and Settings compiled. Delivery, recurrence, reboot and calendar inclusion remain unverified on the handset. |
| Personal memory | Settings and forget tool compiled. Recall after restart, account switch and voice-driven edits remain unverified on the handset. |
| Remaining local actions | Volume, flashlight, foreground app, alarm and timer, contact clarification and cancellation were not measured end to end in this run. |

The single completed physical trial does not establish the 99% target.

## Compound task update

The updated APK installed and launched on the same LAVA (Android 12). All 26 JVM tests passed. The compound tests completed 600 concurrent planner runs with Hindi, Hinglish and English fixtures and checked that dependent steps stop after an unconfirmed prerequisite. These runs simulate hardware outcomes and do not give real device latency.

| Physical case | Outcome |
|---|---|
| Text: media volume kam karo | Android media stream changed from step 9 to 8 out of 15. A key event did not restore the media stream. The handset locked before the Sound Settings slider could be used. |
| Spotify foreground | Spotify was absent from the device package list. |
| Clock | Google Clock resolved as the alarm intent handler. No alarm creation or Clock entry was verified in this run. |
| Voice compound command, memory restart and correction, recipient cancellation | Pending device verification. The handset reached its lock screen before follow-up. |
| Gemini / ChatGPT same-device comparison | No side-by-side run recorded. |

No end-to-end millisecond target was measured. Clock and foreground app verification can require waiting on Android.

## Unlocked handset follow-up

- Entered the full three-step Hinglish request in ISHA's normal text composer. Android registered 2 December 2026 at 07:00 IST as its next alarm. Google Clock showed the enabled 7:00 AM entry marked Tomorrow. The media stream changed from 9 to 8 of 15.
- Disabled the test alarm and verified that Android had no next alarm. Restored media volume to 9 in Android Sound Settings and checked the stream.
- Spotify was absent. On the updated APK, the standalone text request explicitly reported that Spotify was not installed or could not be launched. The app stayed in the foreground. The rebuilt APK installed and the 26-test suite passed.
- The host speech output failed before a spoken prompt could reach the handset microphone. Acoustic compound acceptance remains pending. No user-facing elapsed time or Gemini/ChatGPT parity is claimed.
