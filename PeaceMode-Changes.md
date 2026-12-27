# PeaceMode 1.4.39

Package `app.peacemode` · version code 47 · target SDK 35 · minimum SDK 29

- Incoming calls during an existing call have a separate waiting notification, soft tone and actions for declining, holding or ending the first line before answering.
- Connected calls share one charcoal panel with a two-row control grid, speaker, a red hang-up button and an icon-only keypad. Back minimizes the screen. The keypad includes close, erase and long-press clear.
- Carrier video uses the current Telecom session. The app requests camera permission when needed. Camera capture in contact photos and chat attachments also checks permission. Gallery selection remains independent.
- Clock, Recorder and History have their own tabs. History supports long-press selection, Select all, filtered selection, confirmation and partial failure reporting.
- Calls search has a shared clear control and Back handling for both Recents and Contacts.

## PeaceMode 1.4.38

Package `app.peacemode` · version code 46 · target SDK 35 · minimum SDK 29

- Dial-pad suggestion rows place a call to the displayed match. Tapping the number uses the typed value. The original line stays selected in Add call. Long-press the number to edit a photo.
- Incoming calls use a 38% upward slide from either handset. Check early release, accidental taps, canceled gestures, a held line and changing orientation on a phone.
- SMS reply has three presets, custom text and a SIM selector. Check permission denial, cancellation, remote hangup, Focus timers and a successful rejection. Verify one SMS on the selected SIM only for a confirmed manual rejection.

## PeaceMode 1.4.37

Package `app.peacemode` · version code 45 · target SDK 35 · minimum SDK 29

- Add call uses PeaceMode's Calls page in the call task. Use Recents, search Contacts, select from multiple numbers or type on the usual dial pad. The pinned return button cancels the pending selection and requests resume of the held call.
- The picker checks the exact pending request, hold status and original Telecom account. A second call is submitted only once. Regular Calls browsing keeps its normal contact details, history actions and SIM buttons.
- Hold Send on text SMS for Schedule message. Later today adds an hour rounded down to the minute. Tonight is 8 PM and Tomorrow morning is 9 AM in local time. Duplicate and expired options are omitted. The custom date and time controls support other times.
- Confirm with Save schedule. The original draft clears on successful storage. A changed draft stays intact. Scheduled bubbles have an Edit or cancel control. Text messages use the subscription saved with the schedule. A missing SIM does not trigger automatic resending on another one.
- Scheduled messages use the existing local database, AlarmManager and delivery callbacks. Exact alarm permission improves timing. The app can also use an inexact alarm. Carrier delivery times may vary.

## Phone checks with consenting test contacts

1. Open an SMS draft, then start a call. From the connected call, open Add call. Check Back, Cancel and the return bar on the Calls page and dial pad. Check the original line resumes and the draft in the launcher task is intact.
2. Select a recent call, contact with two numbers and dial-pad match on separate attempts. Verify the account, hold, swap, merge and recording controls. Confirm that ending the first call closes the picker.
3. With each available SMS SIM, try a normal tap and a long press. Confirm the long press sends nothing immediately. Check haptics with keypad vibration on and off, custom timing, cancellation, rescheduling, and delivery after leaving the app. Check an attachment cannot be scheduled as a text-only SMS.
4. Check an unavailable scheduled SIM fails visibly without using another SIM. Check the scheduled list after reboot and with exact alarm access unavailable.

## PeaceMode 1.4.36

Package `app.peacemode` · version code 44 · target SDK 35 · minimum SDK 29

- InCallActivity and CallControls add a manual recording toggle with elapsed time, a separate dial pad for adding a line and carrier-dependent swap and conference controls.
- PeaceInCallService tracks foreground and held lines, handles parent and child calls, verifies the original Telecom account before dialing and closes capture on hold, disconnect or removal.
- PeaceStore and RecordingsSettings save Off, All calls or Unknown numbers only. Recording starts only after connection. Unknown requires a successful lookup. MainActivity handles the permission prompt.
- VoiceRecorderService tries the call source, voice recognition and microphone in order, reports mic fallback and stops on reported silencing. VoiceInputPanel coordinates microphone use with voice messages and dictation.
- RecordingCatalog and ClockRecorderPage group saved calls under Call Recordings and reuse playback, rename, share and delete. A separate display title preserves the category on rename.
- CallingFeaturesTest covers recording policy, conflicting audio use, file validation and call control states. The app module version is now 1.4.36.

## Phone checks to run with consenting participants

1. Check default Off, denied microphone access, manual start and stop, hangup and a voice note already recording. Listen to both sides of a sample on each audio route. A successful file save alone cannot confirm remote audio.
2. Confirm the two auto-record scopes with saved and unsaved numbers. Deny contact access, decline a call in Focus and check that no recording starts. Check permission denial and Android blocking a background start.
3. Open Add call, cancel before and after hold, then verify the first line resumes. Check the second call uses the original SIM. Swap twice and test both supported and unavailable merge. Confirm the participant count, speaker, mute, record, minimize, return and end controls on the parent.
4. Check call filtering, playback, rename, share and delete using a test recording. Verify existing SMS, Focus exceptions and voice notes still work.

## PeaceMode 1.4.35

Package `app.peacemode` · version code 43 · target SDK 35 · minimum SDK 29

- Contact details now include sharing and deletion in Contacts, Recents and individual call details. When several contacts share a number, choose the person first.
- Preview the selected name and number, then share a vCard or plain text. Temporary cards use a private cache directory and read-only URI grants. Cards over one day old are cleared on the next card export.
- Deletion requires confirmation and contact write access. The app verifies the contact identity, number and source versions so it can cancel if the record changes. It only deletes writable records.

## Checks on a phone

1. Use a disposable test contact with two numbers. Confirm that only the selected number appears in the share preview. Cancel both share methods and verify the contact remains.
2. Check Share number for an unsaved caller. No contact deletion action should appear.
3. For a disposable contact, cancel deletion once. Open the prompt again, edit that contact elsewhere and verify stale deletion fails. Reopen and confirm deletion for the test contact. Check that call and message history remain.
4. Test a read-only contact, a denied permission, and two records sharing a number. Confirm the second record is unaffected when deleting the first.

## PeaceMode 1.4.34

Package `app.peacemode` · version code 42 · target SDK 35 · minimum SDK 29

- The dial pad now uses the stock reference proportions and the active PeaceMode theme. It offers separate SIM buttons when two phone accounts are available, checks the selected account again before calling and retains automatic emergency routing.
- A contact or unsaved number can have a private photo. Gallery and camera capture lead to a circular crop preview with zoom and pan. The same photo appears in Contacts, Recents, details, editing and calls. Initials are used when no image is available.
- Database version 16 adds a compressed image table with contact and number links. AndroidX handles photo selection and camera output uses a private temporary file. No camera or general media permission is requested.
- The Windows build helper uses the included Gradle wrapper so AndroidX resources are packaged correctly.

## Checks on a phone

1. Check the SIM labels and Calls and Contacts shortcuts in portrait. Type and delete digits while watching the bottom panel. Check a short landscape window.
2. Use a test contact with two numbers. Choose a photo, reposition it, save and reopen the app. Verify the avatar in Contacts, Recents and an incoming and connected call.
3. Try the camera, cancel once, then change the photo. Remove the photo and confirm that the gallery original is untouched.

## PeaceMode 1.4.33

Package `app.peacemode` · version code 41 · target SDK 35 · minimum SDK 29

The dialer opens without a placeholder. Typed digits appear centered above up to four matches. The four rows of borderless keys stay fixed, with Hide keypad, Call and Backspace along the bottom. The existing SIM chooser still handles outgoing calls.

**Settings → Quick controls → Keypad / Button Vibration** saves the preference locally. It defaults to on. Tap feedback follows the device's touch feedback settings. Turning the switch off also stops active app vibration, leaves alarm audio intact and keeps ringtone-only alerts available. Per-mode vibration selections are preserved.

## Checks on a phone

1. With touch feedback enabled in Android, tap and swipe between tabs. Enter a digit, check its alignment above the matches, then paste a long number. Hold backspace to clear. Try a microphone button.
2. Turn the switch off, restart PeaceMode and repeat. Confirm the toggle stays off. Check mute and the in-call keypad after returning to an active call.
3. Check incoming calls with the phone set to vibrate only. Calls should stay visible without sound or vibration while the switch is off. Turn it back on to restore the original behavior.

## PeaceMode 1.4.32

Package `app.peacemode` · version code 40 · target SDK 35 · minimum SDK 29

- The dial pad keeps its six fixed rows at the bottom. Contact matches scroll in a separate area above the panel. Hold backspace to clear the number with system long-press feedback.
- Long-press a Focus mode to confirm deletion. Ending a running mode releases PeaceMode's interruption settings. Deleting a mode clears its schedule, alarms, greeting and Priority Circle assignments while preserving session history. The tile falls back to an available mode. Built-in modes can be restored with default settings.
- The call screen runs in its own task. Back and the top arrow close the screen without hanging up. Call updates leave the main app open. The ongoing notification and the top bar return to the call.

## Checks on a phone

1. Type and delete a matching prefix, select a result and hold backspace. Check that the keypad stays fixed, the results clear and hold feedback follows system settings.
2. Cancel deletion, then delete a disposable active mode. Check the prior interruption policy and the next scheduled alarm. Reopen Focus and restore a removed preset.
3. During a call, leave using the arrow or Back. Reopen the launcher, hold and resume the call from a headset, and check that the main app stays open. Return from the bar and the notification separately. End the call and check that both disappear.

## PeaceMode 1.4.31

Package `app.peacemode` · version code 39 · target SDK 35 · minimum SDK 29

## Dial pad changes since 1.4.30

- `CallsPage.kt` opens the dial pad, updates its contacts when loading finishes and keeps the existing call, emergency and SIM selection paths.
- `DialPad.kt` gives contact matches their own scrollable area above the number. The number, four rows of keys and Call stay anchored at the bottom. On roomy screens, keys are 76 dp tall with 10 dp between rows. The controls adapt to shorter windows. Background lookups discard outdated results.
- `PeaceSheets.kt` shares the sheet styling and drag handle while keeping the dial controls outside the scrolling area.
- `MainActivity.kt` closes the dial pad on destruction. `DialPadTest.kt` checks sizing across densities, T9, prefilled numbers, multiple matches, deleting digits and empty results.
- `app/build.gradle.kts` and `tools/Build-SdkApk.ps1` set the new version. `README.md` and `PeaceMode-Changes.md` describe the controls and checks.

## Checking the dial pad on a phone

1. Open Calls and the dial pad. Type a frequent prefix, add digits until there are no matches, then delete digits. Check the number, all keys and Call stay in place.
2. Scroll the top matches. Tap one to fill the number. Check the last digit is visible even with a long number. Clear the field and hold 0 for +.
3. Check both a tall portrait window and a short landscape window. Use Back to dismiss the sheet.

## PeaceMode 1.4.30

Package `app.peacemode` · version code 38 · target SDK 35 · minimum SDK 29

## Changes since 1.4.29

- `Appearance.kt` waits for an attached decor view before applying system bar icon contrast. This addresses a Realme call screen crash that interrupted delayed decline.
- `PeaceInCallService.kt` tries disconnect if an automatic reject throws while the same call is still ringing. It logs the rule and request without contact details.
- `MainActivity.kt`, `PeaceStore.kt`, `SmsRouting.kt` and `CallerSms.kt` add a separate Reply SIM setting. Automatic keeps the previous incoming SIM preference. Android's default can be used if the chosen subscription is unavailable. A generic carrier failure on an active line will not trigger a second send.
- `RegressionTest.kt` covers a four-second Busy delay, redial exceptions and the separate caller reply line.
- `app/build.gradle.kts` and `tools/Build-SdkApk.ps1` set the build version. `README.md` and `PeaceMode-Changes.md` document setup and the change history.

## PeaceMode 1.4.29

Package `app.peacemode` · version code 37 · target SDK 35 · minimum SDK 29

## Changes since 1.4.28

**Outgoing and automatic SMS.** The picker and sender use the same subscription lookup. Android supplies the active subscription IDs. Slot numbers are display labels. If a saved SIM or manager is invalid, PeaceMode checks the Android SMS default and the system manager. A single remaining active SIM is also eligible. With two active lines, set a default SMS SIM in Android so automated replies have a route when the incoming account is hidden.

A confirmed routing failure can trigger one fallback within 60 seconds. Every segment must have failed for a routing reason. A successful part, a delivery report, a deleted message or a newer send attempt blocks the fallback. Stopping live sharing cancels pending location retries. A generic error 1 on a still-active subscription with no routing indication is displayed for diagnosis. Check the subscription ID and modem code if supplied. A manual resend can use the verified system manager for the default SIM. SMS sent through a fallback SIM can incur charges on that line.

**Calls.** A protecting session uses its own mode settings. Ring, silence, immediate decline, delayed decline, Priority Circle, starred contacts and the repeat setting are evaluated separately from notification quieting. The independent single-contact override retains its original precedence. Android's effective call policy is checked after activating notification quieting from an unrestricted state. PeaceMode removes its own restriction if the system also blocks calls. Other DND rules and the phone’s silent setting remain under the user’s control.

A rejected call retains its call log entry. If Telecom still routes it to the dialer, PeaceMode disconnects that ringing call and checks again before trying the other Telecom action once. A delayed decline rechecks the mode and exceptions without counting its own history record as a redial. Automatic SMS remains opt-in and follows the configured cooldown. A silence followed by a decline shares one SMS reservation.

**Contact chats.** The thread is a full-screen activity page. The list header is removed from the view hierarchy while the thread is open. One contact bar contains Back, name, number, SIM selection and the overflow menu. The input stays below the weighted message list with system bar and keyboard insets applied once.

## Changed files

| Files | Work |
| --- | --- |
| `app/build.gradle.kts`, `tools/Build-SdkApk.ps1` | Update both build paths to 1.4.29. |
| `SmsRouting.kt`, `SmsThread.kt` | Validate manager identities, choose active subscriptions, classify retryable failures and normalize formatted numbers. |
| `CallerSms.kt` | Resolve caller accounts, handle sent callbacks and bound retries, and preserve failure details. |
| `PeaceStore.kt`, `ChatStore.kt` | Upgrade the database from version 14 to 15, preserve the reply subscription, and atomically check multipart retry eligibility. |
| `SmsComposerActions.kt`, `LocationShareService.kt` | Revalidate scheduled SMS at save time and limit location retries to the active share. |
| `PeaceEngine.kt`, `IncomingRules.kt` | Read a consistent session and mode, recheck delayed declines and carry incoming SIM details. |
| `PeaceCallScreening.kt`, `PeaceInCallService.kt` | Hand off rejection decisions, protect answered calls and recover if a Telecom action is ignored. |
| `PeacePlatform.kt`, `CallNotices.kt` | Check the effective call policy and release PeaceMode-owned quieting on exit. |
| `MainActivity.kt`, `SmsConversations.kt` | Detach and restore the list while preserving its scroll position. |
| `PeaceSheets.kt`, `SmsComposer.kt` | Make the full-screen layout the page root and synchronize the SIM pill with actual manager selection. |
| `RegressionTest.kt` | Cover manager failures, verified fallback, retry limits, delayed exceptions, DND and number formatting. |
| `README.md`, `PeaceMode-Changes.md` | Document installation, behavior and verification. |

## Phone checks

1. If using the transport ZIP, extract it in Files on the phone, then open `app-debug.apk`. The source ZIP is for Android Studio.
2. Allow SMS sending and Phone access. Send a test text to a consenting number on SIM 1, then SIM 2. Check the sender on the receiving phone. Try one long SMS and a live location update. Stop sharing after the test. Carrier charges may apply.
3. If a message fails, check the full error line, including the subscription and any modem code. Error 1 alone does not identify a single cause. Check whether a multipart text partially arrived before manually retrying.
4. With a normal ringer and no other DND rules, grant DND and call-screening access. Make PeaceMode the default Phone app for the backup and delayed decline paths. Test Ring, Silence, Decline and delayed decline, then test an exempt number and a repeat caller. Verify one reply within the chosen cooldown, and end the mode to check restoration.
5. Open a chat from the message list and from call history. Check the contact bar, SIM picker, selection, typing, rotation and Back. Check the keyboard on the smallest supported phone.

## Verification

Run the Gradle wrapper with JDK 21 and SDK 35 using the tasks `testDebugUnitTest` and `assembleDebug`. The suite includes 23 JUnit tests, with 48 model checks inside one test. SQLite checks covered the version 15 upgrade, cooldowns, and multipart fallback conditions. Carrier SMS, calls, DND changes and keyboard behavior require verification on the device.
