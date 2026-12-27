# PeaceMode

Push the extracted project contents to the repository root. Keep `.github/workflows/build-apk.yml`, `gradlew` and `app/` at that level. Android CI runs on pushes and pull requests and can be started manually from Actions. After the tests and debug build pass, open the run and download the PeaceMode-debug artifact. GitHub uses a temporary debug key. An existing installation signed with another key cannot be updated with that build.

PeaceMode 1.4.39 is a native Kotlin Android default Phone app with manual and scheduled focus modes, Priority Circle, an independent single-contact call rule, and editable SMS automations. It supports Android 10 and later and uses SDK Platform 35 for builds.

- **Dial pad** – Tap the displayed number or a suggestion to call. Add call keeps the original line. Normal taps use the default calling account or offer a SIM choice. Long-press the entered number for photo editing, copying and pasting.
- **Call waiting** – When Telecom delivers another incoming call during a connected call, a waiting prompt shows the current caller and the new caller. With no protecting mode, the waiting line bypasses automatic rejection and silencing. A protecting Focus or Sleep mode still applies. Hold & Answer waits for hold confirmation. End & Answer ends the original call first. Decline acts on the waiting caller only. The network and phone must support call waiting.
- **Connected calls** – Back minimizes the call window. The keypad displays recently entered DTMF digits. Erasing them only affects this display. Video call requests an upgrade on the same line when both endpoints report two-way video support. It needs camera permission and carrier acceptance. The camera preview is shown while the negotiated video panel is visible.
- **Search** – In Calls, use Back or × to clear Recents or Contacts search before navigating away.
- **Incoming calls** – Slide the red or green handset upward to decline or answer. SMS reply lets you choose a sending SIM and decline with a preset or custom text. A missed call or unconfirmed rejection cancels the reply.
- **Contact sharing and deletion** are available in Calls → Contacts and Calls → Recents. Tap a row to view the number. Share a contact card or text through Android's chooser. Only the name and selected number in the preview are included. Unsaved numbers have a Share number action. Deleting a saved contact affects all its editable numbers and can sync to other devices. Read-only entries, call history, messages, private photos and PeaceMode rules remain.

- **Contact photos** can be added from a saved contact, recent call or a number typed on the dial pad. Tap **Add photo** or **Change photo**, then choose from the gallery or open the camera. Drag and zoom inside the circle and tap **Save photo**. These pictures stay in PeaceMode's private SQLite database. Removing one restores the initials without changing Android Contacts or the gallery.
- **Dual SIM** shows two themed call buttons when Android reports two callable SIM accounts. Each button uses its own Telecom account. Android chooses the route for emergency calls. On compact windows the Calls and Contacts shortcuts make room for the keys.

- **Settings → Quick controls → Keypad / Button Vibration** starts on and remembers your choice. It adds light feedback to dial-pad taps, call and microphone buttons, recorder controls and tab changes when Android touch feedback is available. Switching it off also suppresses app vibration for incoming calls, mode alarms and hardware shortcuts. A phone set to vibrate only will show incoming calls silently. Android keyboard and system notification preferences remain separate.

- **Focus** starts modes on demand and lets you pause or resume the current countdown. In a mode’s settings, **Preview SMS** shows the current reply draft or its default with placeholders filled in. Timing uses the active session if available, or the entered duration as if starting now. The preview uses an unsaved caller and sends no SMS.
- **Single contact** keeps one rule active until you turn it off. Declines can send your saved SMS when you turn on the reply switch.
- **Managing modes** works from Focus. Hold a mode and confirm **Delete** to remove it. Deleting a running mode ends its session. **Restore built-in mode** adds a removed preset back with default settings.
- **Calls** offers Recents and an alphabetically indexed Contacts view. Call History and caller details let you create and edit Android contacts inside PeaceMode. Type a number or use the letters on the keys to find a contact. Tap a match above the dial pad to call its full number. Tap backspace for one digit or hold to clear. Long-press 0 on an empty number to enter +. Use a bottom SIM button to choose the line explicitly.
- **During a call**, use Back or the top arrow to leave the call screen. Tap the ongoing notification or **Active call · Tap to return** in PeaceMode to reopen it. Only the end-call control hangs up.
- **Inbox** shows screening decisions and automated-SMS results. Tap **SMS** for **My Notes** and recent conversations, or tap **+** to focus the contact and number search. The **Screened calls** three-dot menu opens Inbox management.
- **Settings** lets you edit emergency SMS keywords and their timing, the SMS reply cooldown, and the default reply template.
- **Call automation** lets you silence and decline unsaved callers when no higher-priority rule applies. Its optional **Automatic SMS for unknown callers** switch starts off. Use **Edit unknown-number SMS** to write or preview the separate reply.
- **Settings → Appearance** provides four native **Text style** options and an editable **Dark background**. Warm Charcoal is the default dark shade. **Pitch Black** gives an OLED-black page background. The preset and HSV/hex picker previews the saved color and darkens bright choices for text contrast.

## SMS and interruption setup

See [the change list](PeaceMode-Changes.md) for the repaired paths and device checks. For a build from this archive, use the included Gradle wrapper with SDK Platform 35 and Gradle JDK 17 or 21. Android Studio creates local.properties when you open the project.

1. Open **Settings → Privacy & Messaging → Set as default SMS app**, or select PeaceMode in Android’s default apps. The default role is optional for ordinary SMS sending. Grant SMS and notification permissions when prompted. Incoming SMS and successfully sent texts are stored in the Android SMS provider when PeaceMode owns the role. Incoming MMS support is limited to carrier notification records. Keep a full MMS client as the default if you depend on receiving MMS attachments.
2. Choose a SIM in the conversation, or configure a default SMS SIM in Android. If the saved SIM is inactive, manual texts, location updates and caller replies may use the default SMS SIM. A confirmed subscription failure can trigger one retry when every segment failed and there is no delivery report. Carrier charges may apply. With multiple active SIMs and no default, explicitly choose one to avoid a failed send or an unexpected carrier choice.
3. Grant Do Not Disturb access for quiet modes. Use the default Phone role for delayed decline. Screening alone can silence a call or decline it immediately. Set the call policy in each mode. Enable the Priority Circle or starred-contact exceptions you want, and grant Contacts access for stars. Repeat callers follow the global setting unless you override it for that mode. With **Automatic SMS** and SMS sending permission, a silenced or declined caller can receive one reply subject to cooldown. Delayed decline sends at the silence step. A timed cooldown continues across mode changes.
4. Enable **Auto-reply on WhatsApp too** to opt in. Notification access enables direct replies to supported one-to-one WhatsApp notifications. The separate accessibility service is only needed for a prepared chat after a declined call. A matching draft, recipient and session are required. Android can prevent a background chat launch. A 30-minute cooldown per number applies across both routes.
5. Use **Clock → Timer** for countdowns. Allow alarms and notifications for timely audible alerts and a stop button. The fallback may be delayed by Android.

## Countdown and wake-up alarms

Open a mode’s **Start** sheet for a one-time countdown or exact wake-up time. To change the default timer, open the mode’s settings. An exact time uses its next occurrence. Pausing a countdown freezes it. Pausing a fixed-time session lifts its protection while keeping the time it ends. A scheduled mode uses its own configured end time.

**Ring alarm when mode ends** starts enabled for Sleep and can be enabled per mode. Choose an Android alarm tone or an audio file, gradual volume over 30 seconds, and vibration. An audible alarm follows Android’s Alarm volume and interruption settings. Open **Settings → Wake-up alarms → Open alarm access** to grant Alarms & reminders, notifications, and full-screen notifications as needed. PeaceMode uses an exact Android alarm clock for wake-ups and snoozes when exact access is available. Android can defer the fallback with exact access off.

When the mode expires naturally, the alarm displays the time, missed and declined call counts, and incoming message counts for the session using the history PeaceMode can access. The lock-screen alert offers **Dismiss** and **Snooze +5 min**. Snoozing schedules the alarm again while Focus remains ended. A snoozed alarm can be cancelled from Focus. For a device check, set a one-minute mode, turn off the screen, and test the selected alarm tone, snooze and dismissal.

## Recordings

Open **Clock → Recorder** or **Settings → Recorder → Open Clock · Recorder**. **Record** uses the microphone and saves an M4A under PeaceMode’s private recordings directory. Use **Stop & save** in the app or from the recorder notification. The recording can continue with the screen off. Open **Clock → History** to browse the recording list. It shows local recordings, saved greetings, chat audio and audio in My Notes, newest first. It includes inline play, pause, seeking, sharing, renaming and deletion.

Use **Import audio or voicemail** to add an exported audio file.

Long-press a History row or tap **Select**. Tap additional rows or choose **Select all** to select the current list. Confirm **Delete selected** to remove those items. Deleting a chat clip, note or greeting also removes it from its original location in PeaceMode. Use the Call Recordings filter first to select only recorded calls.

### Call recording

Get consent from everyone on the call. Tap **Record** during a connected call and grant microphone access. A timer, **Stop** button and foreground notification indicate active capture. Stop manually or end the call. Open **Clock → History** and turn on the **Call Recordings** filter to show only calls. Files are private M4A recordings named with a sanitized caller label and timestamp. Renaming changes the displayed title and suggested share name while retaining the original file and its category.

**Settings → Recorder → Auto-record calls** starts off. Select **All calls** or **Unknown numbers only** for subsequent connected calls. Unknown numbers requires Contacts permission and a confirmed unsaved number. It skips hidden numbers, missing contact data and conferences. Voice notes take priority. Holding a recorded line ends its segment. Resuming that line can create a new file. A merged conference may have a new call ID, so check the recording indicator again after merging.

Android normally reserves direct call audio for privileged apps. PeaceMode tries the call source, then voice recognition and the microphone. **Mic only** means the other side may be missing. Speakerphone can help and is never enabled automatically. Android may mute capture or block microphone startup in the background. Return to the call and try **Record** manually if needed. See [Android audio sources](https://developer.android.com/reference/android/media/MediaRecorder.AudioSource#VOICE_CALL) and [microphone services](https://developer.android.com/develop/background-work/services/fgs/service-types#microphone).

### Adding a second call

Unlock the phone and tap **Add call**. The Calls page opens above the live call while Telecom puts the first line on hold. Pick a recent call or contact, choose a number when prompted, or open the dial pad. Tapping a number in this picker places the second call on the first call’s SIM account. PeaceMode waits for confirmed hold and checks that the account is still available. **Cancel**, Back from the picker, or the pinned return bar resumes the original call. The regular launcher task keeps its own navigation and SMS drafts. **Swap** resumes the held line and **Merge** requests a conference when Telecom supports it. The header uses the participants reported by Telecom. Some carriers hide the participant list or disable hold, swap or merge. The End button targets the displayed call, including the entire group when a conference is displayed.

## Scheduled modes

In **Focus**, tap **Create scheduled mode** and give it a name. Choose **One time** for an exam and set its date, start, and end. Choose **Weekly** for classes and set a time window and the days it applies to. All seven days can be toggled individually. Times follow the device's local clock. An earlier end time means the next day, so a Monday 22:00–06:00 run ends on Tuesday.

Tap a scheduled mode to change its time, priority, or **Enable schedule** setting. If several windows are eligible while PeaceMode is idle, the higher priority takes precedence. An active mode keeps its place and overlapping scheduled occurrences are skipped. Scheduled Pause lifts protection within the same configured time window.

Sleep, Study, Work / Meeting, Personal Time, and Busy can all start manually or follow schedules. To check background timing on a phone, grant **Alarms & reminders**, pick a near-future start and end, and lock the screen. Confirm that the selected mode appears and then ends. Check that a weekly schedule skips unselected days and that **End** keeps a currently scheduled mode off for the rest of that occurrence.

## Hardware shortcuts

Open **Settings → Hardware Shortcuts**. In Slot A, choose **Pause mode** or **Turn off mode completely**, then record a volume sequence or choose **Firm phone shake** and its sensitivity. In Slot B, record a distinct sequence to toggle Unknown Number Protection. Each volume recording uses two to four presses within two seconds. A recording cannot contain the other slot's sequence, since that could trigger the other slot first.

Turn on each shortcut you intend to use. For volume buttons, enable **PeaceMode hardware shortcuts** in Android Accessibility settings. PeaceMode observes volume presses without consuming them or reading screen content. Try the shortcuts first on the lock screen with the display awake. Availability with the display asleep depends on the phone. Shake uses a foreground sensor service only during active Focus. If Android prevents the service from starting in the background, open PeaceMode with Focus active. Add **Unknown Protection** in Quick Settings as a button fallback.

To test Slot A, start Focus and trigger Pause, then resume, select Turn off and trigger it again. Try both methods with Focus paused or off to confirm they leave the current state alone. To test Slot B, turn Focus off and trigger the recorded combo twice. It should switch protection on with one long pulse, then off with two short pulses. Confirm the corresponding status notifications with notification access enabled.

## Contacts and SMS

In **Calls → Contacts**, drag the alphabet rail to jump to a letter. **#** covers names that do not start with A–Z after accent normalization. Tap a contact to see call history or use its phone icon to call. For a contact with multiple numbers, choose which number to open or call.

In a numbered Inbox detail or Call History, **Save contact** opens an in-app form with name, phone number and account. **Add to existing** uses PeaceMode’s searchable contact picker. For a saved number, **Edit contact** saves changes to its writable source. When all sources are read-only, PeaceMode creates and links an editable entry through Android’s Contacts provider. Android chooses the aggregate display name and can still show original read-only details. Enable **Settings → Android access → Modify contacts** to save changes. The app refreshes calling and Inbox labels and matching Priority Circle names after a successful write. Provider failures are recorded under the `PeaceModeContacts` logcat tag.

**Save contact** and **Edit contact** include **Relationship / Tag**. Choose a preset or enter a custom label. PeaceMode writes the relationship to a writable Android contact entry and refreshes the matching Priority Circle label. Aggregated contacts can retain relationships from read-only accounts.

Tap **Send SMS** in Inbox or Call History to compose in PeaceMode. Allow SMS sending when prompted. Tap the SIM pill in the contact bar to choose an active subscription. Grant Phone access to list individual SIMs. Choose **Settings → Caller replies → Reply SIM** to select a line with SMS service independently of chat. **Automatic** uses the incoming subscription when available, otherwise the default or only active SMS SIM. A second call inside a repeat-caller exception window can ring and receives no automated reply. For a fresh Busy test, use a non-exempt caller outside that window and wait longer than the decline delay. PeaceMode stores outgoing text locally, including its send status. **Allow message history** brings in recent device SMS and removes duplicate copies of messages sent by PeaceMode. Automated replies appear in the conversation while their screened-call records are available locally.

Outgoing text bubbles show **🕒** while sending, **✓** after Android accepts all parts, and **✓✓** after carrier reports confirm delivery of all parts. Tap **↻ Resend** on a failed bubble to retry its saved text or attachment in place. A retry sends the entire text again, including any parts the recipient may already have received. Carriers can omit delivery reports. Device SMS history uses Android's saved delivery status.

Media is copied to private app storage and appears in the conversation as soon as the copy is ready. Tap an attachment to open PeaceMode's preview. Images, PDFs, supported audio and video, and plain text have in-app viewers. Other formats show file details.

**Settings → Privacy & Messaging → Internet Media Delivery (Photos & Files)** is on by default. With **Public links · tmp0.cc**, choose an attachment, add an optional caption, and tap **Send**. PeaceMode streams a multipart HTTPS upload and texts the seven-day share link using the selected SMS SIM. Anyone who receives the link can open the file. The host can access uploaded attachments. Availability depends on the public host, the network, and carrier SMS. Failures show their HTTP status, network exception or Android SMS result on the saved bubble. **↻ Resend** uses the stored file and reuses an uploaded link while it is valid. [Public host API](https://tmp0.cc/)

**Internet media setup** also accepts an optional custom Node.js HTTPS URL. Verification uses `POST /auth/send-code` and `POST /auth/verify`. After verification, the app sends the token as a Bearer header to `POST /upload` with multipart field `file`, then sends the returned HTTPS URL by carrier SMS. The app stores the returned ID and deletion token privately for `DELETE /media/{id}` with `X-Delete-Token`. A relay with these four endpoints delivers SMS links. Enable **Use original PeaceMode relay API** before verifying on a server with the original protocol to use in-app delivery for verified recipients. [Original relay deployment](relay/README.md)

**Uploading…** displays progress inside the outgoing bubble. **✓** confirms relay or carrier acceptance, and **✓✓** confirms the receiving app saved the attachment or the carrier confirmed delivery of the link SMS.

When Internet Media Delivery is off, fresh attachments use the carrier MMS path. Android's MMS service requests the cellular MMS network for the selected SIM. Photos are sent as JPEG at a maximum of 1,024 pixels on either edge, with the full binary MMS request under 250 KB or a lower carrier limit. Animated originals play locally and travel as a still image. The chat shows the carrier error when available, and **Send caption as SMS** opens an editable text confirmation. MMS shows **✓** when Android confirms submission.

Long-press a message and choose **Delete**. **Delete for me** removes the message and its attachment on your device. **Delete for everyone** appears on outgoing attachments PeaceMode can revoke. It replaces your message with a deleted placeholder and revokes the hosted attachment. For a direct PeaceMode message, the receiving chat removes its cached copy when it next syncs. For a link SMS, revocation removes access to the hosted file. The recipient's SMS and separately downloaded copies are controlled by the recipient. Pending recalls show their status and offer **Retry remote deletion** in message actions. Older official relay deployments need the bundled server update for recall.

Long-press also offers **Copy text** and **Select more**. Select individual bubbles to enable **Delete selected**. The chat's **⋮** menu opens **Clear entire chat**. Local deletion removes PeaceMode's messages and private chat files, cancels scheduled messages selected for deletion, and hides matching device SMS within PeaceMode. My Notes supports the same long-press actions on notes and note attachments.

The message pill contains **+**, the message field, **Emoji**, and **Gallery**. The adjacent circle switches from **Voice input** to **Send** when the message has text or an attachment. **Gallery** opens Android's photo picker when available.

Tap the microphone and grant access to dictate through Android's on-device recognizer. It requires Android 12 or later and a compatible offline speech language. Use **Insert** to edit the transcript or **Send SMS** to send it. **Voice note** records up to one minute locally and **Attach voice note** adds it as an attachment draft. The panel closes and releases the microphone when PeaceMode goes into the background.

### Composer actions

| Control | Behavior |
| --- | --- |
| **☺** | Open five offline emoji categories or return to the keyboard. |
| **+ → Gallery, Camera, GIFs, Stickers, Files** | Select or capture a file up to 25 MiB. Review its draft bubble, add an optional caption, then tap **Send** to upload it or use carrier MMS if Internet Media Delivery is off. |
| **+ → One-time location** | With location access, insert coordinates and a map link as a draft. Tap **Send** to share the draft. |
| **+ → Live location** | Review the recipient and select a duration and update interval. Start timed SMS map links. Stop from the notification or chat. Each update can generate a billable SMS. |
| **+ → Share contact** | Pick a contact to insert its name and phone numbers into the draft. |
| **Hold Send** or **+ → Schedule message** | Choose the chat SIM, enter a text SMS and hold Send. Choose a future preset or custom date and time, then tap **Save schedule**. The scheduled bubble includes **Edit or cancel**. Android may delay inexact alarms. If the saved SIM is unavailable, the message fails and you can explicitly resend it. |
| **Inbox → SMS → My Notes** | Save private text and file references in PeaceMode's database and independent attachment copies in private local storage. Add a file from the system picker or choose a saved chat attachment. Tap a message footer and choose **Save to My Notes** to copy its text and attachment. |

### Phone verification

1. Confirm PeaceMode has the default Phone role. With Focus enabled, check a Priority Circle contact saved in local format against an incoming +91 number. Repeat with PeaceMode's automatic DND rule active and Android set to ring.
2. Place a regular call in Calls. Check that Connecting appears with the dialed number, followed by the in-call controls. Go home and open PeaceMode from its app icon, then repeat from the ongoing notification. Both should return to the call. Hang up and check that the notification clears. Android uses the preloaded phone app for emergency calls.
3. Receive a regular call with the screen unlocked and again on the lock screen. In PeaceMode Settings, check **Default Phone**, **Notifications** and **Full-screen calls**. On Realme, **Realme call pop-ups** opens app and notification settings for the options your device exposes.
4. Check a new sent message with message history off, then grant history access and confirm there is one copy. Test multipart auto-reply delivery with a carrier that provides reports.
5. Pick a photo and tap its draft bubble. Close and reopen the chat to check the draft stays visible. Start with the public host and an SMS-capable SIM, send a test link, open it, then recall the attachment and confirm the link stops working. With the original verified relay, send to a user on that relay and confirm the receiving chat replaces the recalled bubble after sync. Turn off data to check the exact failure shown on the saved attachment, then tap **Resend** after reconnecting. Open a PDF from a chat and from My Notes. To check carrier MMS, turn Internet Media Delivery off before attaching a new file.
6. Save a contact tag and check its Priority Circle label. Edit or cancel a scheduled SMS and stop a live location session.
7. Open **Inbox → SMS**, then tap a conversation to open its full-screen chat. Check that there is one contact header and the SIM selector opens the correct list. Check that the keyboard leaves the composer visible and that Back returns to the conversation list. Long-press a test conversation, try **Select all** and **Deselect all**, then confirm deletion of only the test conversation. Verify that its device SMS stays hidden and its attachments are removed from PeaceMode.
8. Drag the right-edge thumb through long content in Focus, Circle, Inbox, SMS conversations, Calls, Stats and Settings. Check that the thumb tracks normal scrolling, returns to a slimmer resting size, and leaves shorter lists clear. In Calls, **Load older calls** expands the scrollable history and the Contacts alphabet rail still jumps to letters.
9. Open **Settings**, search for **default phone** and **dark background**, then clear the query. Check that the matching cards are usable and that **Default Phone app** appears at the top of **Android access**.
10. Open **Settings → Phone & voicemail → Incoming call ringtone**. Preview the system default, a device ringtone, and an imported MP3, M4A or OGG file. With a normal ringer profile and no screening rule active, receive an ordinary call and check that the chosen sound stops on answer, decline or the phone's silence action. Repeat with a Focus rule that silences the same caller, then with a Priority Circle caller allowed to ring.
11. Open **Inbox → SMS** with message history access denied. Confirm that the full-screen view opens and displays PeaceMode’s saved conversations or its empty state. Grant access from the view if available, then long-press a test conversation and verify deletion and Back behavior.
12. Long-press a test row in **Calls → Recents**. Select multiple calls, try **Select all** and **Deselect all**, and confirm **Delete**. Check that unselected calls are still available and that linked records disappear from the PeaceMode inbox. **Calls → ⋮ → Clear call history** includes older entries. Test that action only on a log you intend to erase.

## Build on Windows

Open this directory in Android Studio. Install SDK Platform 35, select JDK 17 or 21 for Gradle, and sync. Run this command at the project root.

```powershell
.\gradlew.bat clean :app:testDebugUnitTest :app:assembleDebug
```

The debug APK is at `app/build/outputs/apk/debug/app-debug.apk`. On macOS or Linux use `./gradlew` with the same tasks. For updates over the supplied APK, use the same signing key. [Android command-line build](https://developer.android.com/build/building-cmdline) · [App signing](https://developer.android.com/studio/publish/app-signing)

## Source layout

| File | Purpose |
| --- | --- |
| `Model.kt` | Manual mode expiry, pause accounting, and call decisions |
| `ModeSchedule.kt` | One-time and weekly windows and overlap priority |
| `PeaceEngine.kt`, `PeaceStore.kt` | Session transitions, saved rules, screening history, and SMS results |
| `PeacePlatform.kt` | Android alarms, Do Not Disturb, notifications, and Quick Settings |
| `PeaceCallScreening.kt`, `CallerSms.kt` | Incoming call policies and SIM replies |
| `PeaceInCallService.kt`, `IncomingRules.kt`, `CallNotices.kt` | Telecom, Priority Circle matching, and incoming and ongoing notifications |
| `MainActivity.kt`, `PeaceForms.kt`, `SectionPager.kt` | Swipe navigation, permissions, SMS controls, and pickers |
| `InboxMessages.kt`, `SmsThread.kt`, `SmsBubbleRows.kt` | Inbox recipient search, SMS conversation history, and visible message bubbles |
| `ChatStore.kt`, `ScheduledSms.kt` | SQLite chat history, delivery reports, notes, and SMS alarms |
| `CarrierMms.kt`, `MmsPdu.kt` | Per-SIM MMS submission, carrier result, and WAP send-request encoding |
| `MediaRelay.kt`, `MediaRelayApi.kt`, `PublicMediaHost.kt`, `NodeMediaRelay.kt` | HTTPS media transfers, public and custom SMS links, and the original verified relay protocol |
| `MediaRelayStore.kt`, `MediaRelaySettings.kt`, `MediaRecall.kt` | Relay setup, local status, queued deletion and recipient recall |
| `FastScroller.kt`, `PeaceUi.kt` | Shared slim fast scrolling for native scroll views and lists |
| `relay/` | Self-hostable relay, HTTPS proxy configuration, and protocol checks |
| `SmsInputBar.kt`, `VoiceInputPanel.kt` | Unified message controls, offline dictation, and local voice recording |
| `SmsComposer.kt`, `SmsComposerActions.kt`, `LocationShareService.kt`, `AttachmentFiles.kt`, `MediaPreview.kt`, `ChatNotes.kt` | Composer controls, emoji, in-app media storage and preview, location, and notes |
| `ContactWrites.kt` | Writable contact sources and atomic contact edits and links |
| `Appearance.kt`, `DarkBackground.kt`, `PeaceUi.kt`, `PeaceSheets.kt`, `app/src/main/res/values/colors.xml` and `styles.xml` | Appearance preferences, contrast-based palettes, native fonts, controls, and bottom sheets |
| `CallsPage.kt`, `PhoneCalls.kt`, `CallHistory.kt`, `CallHistorySheet.kt` | Contacts, T9 dial pad, outbound calls, and per-number history |
| `app/src/main/res/mipmap-anydpi-v26/ic_launcher.xml` | Adaptive black-and-white pause-toggle logo shared by the launcher and app header |
| `design/icons/` | Alternative Android vector icons |
| `app/src/test/java/app/peacemode/ModelChecks.kt` | JVM checks, also runnable through a standalone entry point |

## Windows build helper

The PowerShell helper in the tools folder accepts the existing SDK, JDK, output and signing arguments. It now uses the Gradle wrapper to package the AndroidX Photo Picker and its resources. D8Jar and CompilerLib are accepted for compatibility. The first build needs Gradle dependencies cached or an internet connection. Use the same signing key for updates.

The accompanying `PeaceMode-Setup-and-Tests.md` covers the earlier manual mode release and its phone tests.
