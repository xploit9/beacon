# Beacon preview and stable builds

The preview is Beacon's debug build for testing. It installs separately from the stable channel and production app; it does not replace either one.

## Stable channel
- The `stable` build type has application ID `dev.hermes.android.stable` and launcher label "Beacon", so it installs beside production and the preview.
- The 1.2.11 release uses stable version code `157` and version name `1.2.11`. Stable inherits release minification and is not debuggable.
- A stable APK is unsigned unless `beaconStableSigning` (or `BEACON_STABLE_SIGNING`) points to an external properties file with the four Android signing fields. Never store that file or its keystore in this repository. The stable signer is separate from production.
- Release assets are named `Beacon-<version>.apk`, `Beacon-<version>.json` and `Beacon-<version>.json.sig`; Settings **App updates** asks the public GitHub release itself and verifies the APK before installation.

Stable checks GitHub for updates and can also hear about them from Hermes through **Keep connected**. **Update** downloads and verifies the APK's package, version, checksum and signer. Android asks you to confirm installation. When updating both parts, Beacon installs the Hermes plugin first and restarts Hermes if needed. An active call holds the update back; **When Hermes is free** waits for work to finish. Choose **Update the app only** when offered if you want to keep the installed plugin. The preview is installed manually.
- The APK comes from GitHub, not Hermes. It must have the same signer as the installed stable app.

## What the preview is
- The preview is the `debug` build type, not a product flavor.
- Application ID `dev.hermes.android.debug`, so it installs **next to** production `dev.hermes.android` and never upgrades it.
- The 1.2.11 preview uses version code `157` and version name `1.2.11-preview`. The debug manifest sets its launcher label to "Beacon Preview"; the release label stays "Beacon".
- It is signed with the local Android debug key, not the production signer. Android will never accept it as an update to production, and production cannot update it.
- It is a debuggable build. `src/debug/res/xml/fixture_network_security.xml` allows cleartext to `10.0.2.2` for the local crash reporter and to loopback (`127.0.0.1`, `localhost`) for an update device test, and trusts the bundled test-fixture CA (`beacon_fixture_ca.pem`) through `debug-overrides`. Use the preview only on your own test devices.

## Build
From `beacon-android`, with JDK 21 and Android SDK 37:

```
./gradlew assembleDebug          # Windows: gradlew.bat assembleDebug
```

The APK is written to `beacon-android/app/build/outputs/apk/debug/app-debug.apk`.

You do not need `owner.local.properties` or any signing material. Without that file:
- the server address starts blank, so the first screen asks for your Hermes HTTPS address;
- sign-in uses the Hermes OAuth setup wizard;
- Firebase is not configured, so the build has no Firebase push. Incoming Hermes calls reach the phone through **Keep connected** instead (see below).

Never commit `owner.local.properties`, `local.properties`, `.signing/` or a keystore.

## Install
```
adb install -r beacon-android/app/build/outputs/apk/debug/app-debug.apk
```

- **Do not uninstall production Beacon**, and do not install the preview over it. Each app keeps its own data. Uninstalling production deletes its encrypted sign-in, drafts and cache.
- **Sign in separately.** The preview cannot read production's saved sign-in or cache. Use its setup wizard and complete one native Hermes OAuth sign-in for this app.
- To remove only the preview: `adb uninstall dev.hermes.android.debug`.

## What works and what is incomplete
Standard sign-in, chat and history use unmodified native Hermes (`/api/auth/me`, `/api/ws`). The optional Beacon plugin is probed only after sign-in, in the background with a bounded timeout. If it exists, it adds voice and capability information. If it is missing or fails, chat and history keep working and you stay signed in.

History bounds (stock Hermes routes, no plugin needed):
- The conversation list shows the newest 200 conversations of the signed-in profile (archived ones separately). Scheduled-task (cron) runs and conversations without messages are left out, as in Hermes's desktop app, so a frequent schedule cannot push your chats out of the list. Search matches titles and conversation IDs within those 200, and finds words inside message text through Hermes' own search (with the plugin, a message hit opens the chat at that message).
- Opening a conversation loads its recent messages. Scroll back to load older messages when Hermes supplies them, including messages from before a context compression. With the plugin, an older search hit can open in **Earlier in this chat**. Browsing does not start a Hermes agent.
- History reads Hermes' live inventory without resuming an agent, so it can show a reply running on another device; opening a conversation also polls for saved changes, which may not appear until Hermes writes messages.
- After an in-app send, a dropped stream replays from its last event cursor. Partial output and queued prompts stay visible while the outcome is unknown. The queue advances only after a terminal event or a native `idle` status with matching runtime and stored session identities; missing, malformed or transitional status keeps the turn uncertain and reconnecting.
- This is bounded native recovery behavior, not full live-backend or physical-device acceptance.

Deleting a conversation uses native Hermes. Project reservation still requires the optional Beacon plugin. Standard sign-in, chat and bounded history use native Hermes.

Threads and filters (drawer, History; native Hermes, no plugin needed):
- **Threads** are named conversations you come back to, as in Hermes Relay. "New thread" asks for a name; the thread is an ordinary Hermes chat created with its own source (`android_thread`) and your title, which Hermes keeps instead of its automatic title. A repeated name gets a number, because Hermes does not allow two conversations with the same title. The **Threads** folder also lists your Hermes Relay threads. A Hermes that runs its own session authority accepts only its own chat kinds, so there the thread is made as a titled chat that the app marks as a thread (and the Beacon plugin keeps the same mark, so your other phones list it too).
- **Filters**: the History folder chips are **All**, **Unread**, **Threads**, **Pinned**, **Jobs** and your profiles (when there is more than one); the Filter menu sorts by recent activity, newest first or A–Z, shows or hides conversations by where they came from (Web, Terminal, Telegram and so on), and has **This profile**, **All profiles**, **Archived**, **Reset filters**, **Mark all read** and **Clear empty chats**. Hermes applies the source filters, so the 200-conversation window holds only what you choose to see. Show-chats-from and sort choices are remembered on the phone.

Display: Beacon follows the phone for text direction and animations (Android's app language and "Remove animations" settings), and uses Android's font size except for **Message text size**. Settings › Appearance has **Theme**, **Message text size**, **Color style**, and **Language** on Android 13 and later, which opens Android's app language page.

Approvals (composer shield, native Hermes): the shield shows the chat's mode. **Ask for risky ones** and **Hermes decides** come from the profile in Settings › Approvals; **Don't ask** is Hermes's YOLO mode for that conversation only. The shield menu chooses between the profile's mode and **Don't ask**, and shows **Approvals are off** when the profile turned approvals off; when Hermes cannot report the chat's status it says **Couldn't load approvals** and tapping it retries. Ask for risky ones and Hermes decides are changed only in Settings › Approvals.

Conversation actions: long-press any conversation in History (or use the chat's ⋮ menu) to pin or unpin, rename, add it to a project or remove it from its project, archive or delete it. Removing a chat from a project moves it to the profile's own folder; its messages stay.

Assistant (Settings › Assistant): set the assistant's name, profile and model. Its chat always opens in that profile on that model; your other chats keep the profile you picked, and leaving its tab returns you to the chat you had open. The name shows in the app and its calls; the app itself stays Beacon. Turn on **Watch for me** under **What needs you** for alerts or calls, then choose its **Sources** and add rules. Task result notifications open their conversation with the result in a card; tap a scheduled result to expand it, or tap **Copy report**.

Settings are grouped: **Assistant** (Assistant, Profiles, Models, Voice & calls), **Knowledge** (Skills, Memory, Learning), **Abilities** (Tools & commands, MCP servers, Phone access, Agent phone, Approvals), **Work** (Projects, Files, Earlier versions), **This phone** (Chat, Notifications & Keep connected, Appearance, Privacy, App updates, About & licenses) and **Server** (Connection, Who can message, System, Usage, Logs, Terminal).

Chat extras from Relay: quote a message into your reply, attach from the camera or paste an image, open the command list from the attach menu, tap a starter chip (a learned skill, a skill, a command or the last chat), share the whole conversation or copy its ID from the ⋮ menu in debug builds. Messages are grouped under Today, Yesterday or their date, and in-chat search shows how many messages match.

With the Beacon plugin installed:
- **Phones.** Paste the Hermes link into Beacon and sign in with Hermes; that links the phone. Linking needs the Hermes dashboard sign-in. Linked phones are listed in Settings > Connection and on the dashboard's **Beacon** tab, where you can remove them.
- **What needs you.** Turn on **Watch for me**, choose **Notify** or **Call**, pick **Sources** (with **All sources** for every one), and add plain-language rules. Checks use the tools already connected to the selected Hermes profile; the app reports results by notification or call.
- **Voice & calls.** One-tap realtime calls with Gemini Live or Grok, in whatever language you speak (OpenAI Realtime is coming soon). A key entered in Beacon is stored encrypted on the phone and sent only to that provider, never to Hermes. A profile that already has a Gemini or xAI key in Hermes lets the phone use a short-lived pass Hermes gives it for the call. Call audio is never stored.
- **Call history.** Open it from the Beacon chat menu to review call entries and jump to saved transcripts.
- **Keep connected** (Settings → Notifications & Keep connected). A foreground service checks for calls and alerts from your signed-in profiles while Beacon is closed. The page shows the connection state and, when available, the reason a connection failed.
- **Keep call and task history** (same page): Forever (default), 1 year, 90 days or 30 days. This applies only to Beacon's own call transcripts and task history on Hermes. Shortening it asks for confirmation, then deletes older closed calls and finished tasks. Hermes conversations, messages, memories and files are never touched.
