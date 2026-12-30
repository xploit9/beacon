<p align="center">
  <img src="docs/images/beacon-icon.png" width="96" height="96" alt="Beacon app icon">
</p>

<h1 align="center">Beacon</h1>

**Your own Hermes, in your pocket.** Beacon is the Android app for a self-hosted
[Hermes Agent](https://github.com/NousResearch/hermes-agent): one always-on assistant chat, topic threads that take
scheduled posts, voice calls that use your Hermes tools and memory, and a heads-up when something needs you.
The assistant is named Beacon by default; rename it in Settings › Assistant.

## Install

**Install the app, paste your Hermes link, sign in. The app installs the Beacon plugin for you.** Download the latest `Beacon-*.apk` from [Releases](https://github.com/xploit9/beacon/releases/latest) and open it on your phone (Android asks once to allow installs from your browser or Files app). The setup wizard then sets up voice calls, permissions and Keep connected.

Your phone reaches Hermes over a private HTTPS address, such as `https://<your-pc>.<your-tailnet>.ts.net`, and that address is the link you paste.

### No HTTPS address yet?

Paste this prompt into your AI agent (Codex, Claude Code, or Hermes itself) on the computer that runs Hermes. It sets up Tailscale (free), puts your dashboard on a private HTTPS address and tells you when to install the app:

```text
Get my computer ready for the Beacon app: put my Hermes dashboard on a private HTTPS address with Tailscale. Do each step yourself and ask me only when a step needs me. Do not install the Beacon plugin; the Beacon app does that on its own.

1. Install Tailscale on this computer unless `tailscale version` already works.
   - Windows: `winget install -e --id Tailscale.Tailscale` (or https://tailscale.com/download/windows). If `tailscale` is not found afterwards, use `C:\Program Files\Tailscale\tailscale.exe`.
   - macOS: install the Tailscale app from https://tailscale.com/download/mac.
   - Linux: `curl -fsSL https://tailscale.com/install.sh | sh`, then `sudo tailscale up`.
2. Sign this computer in to my Tailscale account (Windows and macOS: open the Tailscale app; Linux: the link `tailscale up` prints). Wait until `tailscale status` shows this computer connected.
3. Ask me to open https://login.tailscale.com/admin/dns, make sure MagicDNS is on, and choose Enable HTTPS under HTTPS Certificates. Wait until I say it is done.
4. Find the port my Hermes dashboard listens on (9119 unless I changed it) and check that http://127.0.0.1:<port>/api/status answers. If the dashboard is not running, tell me and stop.
5. Run `tailscale serve --bg <port>`, then `tailscale serve status` to read the HTTPS address. It looks like https://<your-pc>.<your-tailnet>.ts.net
6. Save it with `hermes config set dashboard.public_url <that address>` (use `hermes -p <profile> config set ...` if my dashboard runs under a named profile).
7. Check that `curl -fsS <that address>/api/status` answers with Hermes' status. Fix anything that fails before you go on, and ask me before you restart the dashboard.
8. Tell me to install Tailscale on my phone (Google Play), sign in with the same account and leave it connected.

Never ask for or print passwords, tokens, Tailscale keys or API keys, and never modify Hermes core. When every step has passed, finish with this message, with the real address filled in:

You're ready. Install the Beacon app on your phone, paste this link, and the app installs the Beacon plugin and walks you through the rest: <address>
```

### Alternative: set up from the PC

Prefer to install the Beacon plugin from the computer first? Give your agent this prompt:

> Install Beacon on my Hermes: download https://raw.githubusercontent.com/xploit9/beacon/main/hermes-plugin/beacon/install/beacon_install.py and run it with Python. Whenever it stops to ask something, it names a flag; ask me, then rerun it with that flag. Show me the link it prints at the end. Never print or store passwords, tokens or API keys, and never modify Hermes core.

Or download [`beacon_install.py`](https://raw.githubusercontent.com/xploit9/beacon/main/hermes-plugin/beacon/install/beacon_install.py) and run `python beacon_install.py` yourself. It picks your Hermes home and profile, installs Beacon, restarts the dashboard if you say yes, and prints the link for your phone. It can also set up the HTTPS address with Tailscale (`--tailscale`). Manual steps: [docs/install-with-agent.md](docs/install-with-agent.md).

<p align="center">
  <img src="https://github.com/user-attachments/assets/05bc3b64-e9d7-48b2-94e7-0661e322d950" width="31%" alt="Beacon chat">
  <img src="https://github.com/user-attachments/assets/20e84c96-cba7-481a-b593-edc0aa3d7b06" width="31%" alt="A scheduled post in a thread">
  <img src="https://github.com/user-attachments/assets/e9954d6f-7348-4751-a7e2-bf845ae2b757" width="31%" alt="A voice call">
</p>

## See it work

**You call Beacon.** It checks the calendar and saves a note to your Hermes memory, all by voice:

https://github.com/user-attachments/assets/14f70977-0855-4e36-a583-0262a7718bf5

**Beacon calls you.** Ask it to ring you about an email. It calls, says why, and drafts the reply:

https://github.com/user-attachments/assets/25658228-96aa-4c44-ba31-dae53892b5ab

The voice is Grok; the caller's side is synthetic speech. Screens and videos come from a demo Hermes with sample data.

## What Beacon does

- **A chat that feels like a messenger.** Grouped bubbles, date chips, long-press to copy, quote, share or read aloud,
  and `/` for Hermes commands. Longer runs of steps fold into one line. Messages sent during a reply appear in the
  transcript immediately. Choose Steer or Queue in Settings > Chat, or use `/queue message` to queue that message.
- **Writing a reply.** Hermes 1.1.0 can suggest your next message. Tap the glowing Send button or use the pencil to edit it first.
  The effort slider uses Hermes' own names and shows the levels your model offers.
- **History that helps.** Open a chat at its first unread message, mark chats read or unread, search across chats
  to the message, and see chats in a calendar. Turn on **Catch me up** for a short summary of what you missed.
- **Threads as channels.** Give a thread a name and an emoji, point a scheduled task at it, and each result arrives
  there as a post. Reply and the answer builds on it ([how threads work](docs/threads.md)).
- **Projects.** Add a chat to a project from its menu. It works in the project's folder and shows the project at the top.
- **Tools at hand.** Tools, under More in a chat's menu, opens your tools and MCP servers, the same controls as Settings.
- **Approvals per chat.** Each chat follows your profile's approval mode, or chooses **Don't ask** for that chat only.
- **Email drafts you can shape.** Ask for an email and it appears as a draft card. Say what to change and it is
  redrafted in place, without adding to the chat; step back to an earlier version, then tap Send.
- **Reply and share.** Answer a reply straight from its notification, and share text, links or photos from any app
  into a Beacon chat.
- **Voice calls.** Talk with Gemini Live or Grok, in any language; switch languages mid-call and Beacon follows (OpenAI Realtime is
  coming soon). Calls use the tools and memory of your Hermes profile,
  and can save new memories like a chat ([how calls use tools and memory](docs/voice-calls.md)). A ball of drifting
  dust shows the call: blue while Beacon listens, amber while it thinks, green while it speaks, and it swirls and
  scatters while someone talks. Call text is saved; audio is not kept.
- **What needs you.** Beacon watches what your Hermes can reach and tells you, or calls you, when something matters.
  Pick which sources it watches, write rules like "Call me if a client moves a meeting" and teach it with
  **Important** or **Not important** on an alert. Keep the choice for that alert or save a rule.
- **The side button, even locked.** Hold it and the assistant talks at once over any app or the lock screen. Personal
  things wait for the unlock, unless you allow them in Settings > Assistant ([phone access](docs/phone-access.md)).
- **Passwords & Logins.** Hermes' own vault on your phone: see what is saved for a profile, add a login, card or address,
  remove one, and unlock 1Password or Bitwarden. When Hermes asks to save a login or for a code, you answer on the phone,
  and a card is only ever filled after you approve it.
- **Private chats and privacy.** **Private chat** asks Hermes to leave the chat out of memory and keeps its messages out of Beacon's phone cache.
  Beacon hides sign-in codes it recognizes from the lock screen, **Incognito keyboard** asks your keyboard not to learn,
  and **Sign out and erase this phone** clears saved Beacon data on this phone.
- **All of Hermes.** Profiles, skills, memory, schedules, files, Kanban and Bot Mode, with screens that open ready.
  Editing a profile in Settings keeps the active chat profile; switch chats' profiles from the top drawer selector.
  Check-in calls (every hour to once a day) and profile descriptions and instructions are edited in the app.
- **See what Hermes is doing.** **Running now** shows live work to watch, steer or stop, with **Undo**; a goal bar pauses,
  edits or clears the goal. Undoing a reply can put back the files Hermes changed, once file checkpoints are on in Hermes.
- **Terminal.** Open a terminal on the Hermes computer. Pick a PIN once; it locks after 15 minutes without use, and
  tabs keep their last text.
- **Files and media.** Browse files as pictures or a list, and ask Beacon about any of them. A video in a chat plays in
  place, full screen, with speed control, and big videos and audio play while they load.
- **Tasks.** Open **Schedules** or **Board** under Tasks. Pick a schedule's model and effort, or open the schedule from its failure card.
- **Updates from GitHub.** Beacon tells you when a release is out; tap Update for the app and the Hermes plugin.
- **Foldables.** A folded phone opens to History. With room on the unfolded screen, open code, a page or a PDF beside the chat.
- **Your language.** The app follows your phone's language in 16 languages, including right-to-left Arabic.

## The journey

Every screen below is Beacon on Android, signed in to a demo Hermes.

**1. On your computer.** After the install, the dashboard's **Beacon** tab lists linked phones. If Hermes has a public HTTPS address, the tab also shows the link to paste into Beacon.

<p align="center">
  <img src="https://github.com/user-attachments/assets/20933d6d-9318-410d-a100-6fa1fff6b3f4" width="80%" alt="The Beacon tab on the Hermes dashboard">
</p>

**2. Connect.** Paste the link and sign in on Hermes' own page. That links the phone; there is no code or QR step.

<p align="center">
  <img src="https://github.com/user-attachments/assets/71d1f2ea-c9ec-466a-8781-6fff07e95e01" width="23%" alt="Paste the Hermes link">
  <img src="https://github.com/user-attachments/assets/a314c721-b9ad-492e-98e2-c6a284390080" width="23%" alt="Sign in with Hermes">
  <img src="https://github.com/user-attachments/assets/7b8146c2-a291-4957-b094-daaeec8c0ace" width="23%" alt="The Hermes sign-in page">
  <img src="https://github.com/user-attachments/assets/0b03eed4-1af2-47b2-b71d-60ceaa1743ba" width="23%" alt="Connected">
</p>

**3. Voice.** Pick a provider and choose how calls sound. Add a key in Beacon or use a supported key already in Hermes. You can skip this and set up calls later.

<p align="center">
  <img src="https://github.com/user-attachments/assets/bd391502-b138-45ba-ad4a-a19ec986f60b" width="31%" alt="Choose a voice provider">
  <img src="https://github.com/user-attachments/assets/cec4327f-53e9-4e5a-9f82-5f00a726b122" width="31%" alt="Pick a voice">
  <img src="https://github.com/user-attachments/assets/a453b7e7-d705-4a1e-b1b2-f68a05f16b2d" width="31%" alt="Beacon answers after checking the calendar">
</p>

**4. Talk to Beacon.** Ask about your day, have it draft a reply, use `/` commands, and set approvals for the chat.

<p align="center">
  <img src="https://github.com/user-attachments/assets/05bc3b64-e9d7-48b2-94e7-0661e322d950" width="23%" alt="Plan the day from calendar and inbox">
  <img src="https://github.com/user-attachments/assets/2831e1c4-279d-42b8-b487-8d934bb2b62b" width="23%" alt="A drafted reply">
  <img src="https://github.com/user-attachments/assets/d7686bee-d635-4754-bb6b-852be5b24640" width="23%" alt="Slash commands">
  <img src="https://github.com/user-attachments/assets/d6f2cd69-67c4-48ca-9a1a-491b517863e0" width="23%" alt="Approvals in this chat">
</p>

**5. Threads as channels.** Start a thread, give it a scheduled task, and read the posts like a channel.

<p align="center">
  <img src="https://github.com/user-attachments/assets/d675c9e6-83d0-4a4d-a167-6d72928eefb7" width="23%" alt="New thread">
  <img src="https://github.com/user-attachments/assets/b1a2624d-8fb7-46b1-a7ed-1ffdaa5436ee" width="23%" alt="A scheduled post">
  <img src="https://github.com/user-attachments/assets/20e84c96-cba7-481a-b593-edc0aa3d7b06" width="23%" alt="The post arrives">
  <img src="https://github.com/user-attachments/assets/5164349d-9526-41ca-8b8a-8f188411feed" width="23%" alt="A reply builds on it">
</p>

<p align="center">
  <img src="https://github.com/user-attachments/assets/fc43815d-bf7a-4ca8-8287-2e0a1bae20f2" width="31%" alt="Scheduled posts for the thread">
  <img src="https://github.com/user-attachments/assets/3dc7d52a-6394-4c50-9127-60d91484fc5e" width="31%" alt="Threads">
</p>

**6. Projects and tools.** Add a chat to a project and it works with the project's files. Tools and MCP servers are one
tap away.

<p align="center">
  <img src="https://github.com/user-attachments/assets/332087d1-59a0-43d9-a6d4-55529513e0f3" width="23%" alt="Add to project">
  <img src="https://github.com/user-attachments/assets/902c558c-47aa-4c37-b6b3-ab11fb19a597" width="23%" alt="A chat in a project">
  <img src="https://github.com/user-attachments/assets/945f17f3-4a9f-4530-bc79-7c5b846331e9" width="23%" alt="Tools">
  <img src="https://github.com/user-attachments/assets/de0b51cc-2e72-411b-8570-10c564535d08" width="23%" alt="MCP servers">
</p>

**7. What needs you.** Turn it on, choose Notify or Call, and add your own rules.

<p align="center">
  <img src="https://github.com/user-attachments/assets/5e51e140-22a9-4790-ae53-fa8bca8fa78c" width="31%" alt="What needs you">
  <img src="https://github.com/user-attachments/assets/8d67816a-d605-48c9-931f-11ec4bc4a47d" width="31%" alt="Add a rule">
</p>

**8. The rest of Hermes.** Chats, settings, updates and a light theme.

<p align="center">
  <img src="https://github.com/user-attachments/assets/cb6ba6a1-7936-4671-b631-7a7ff255bfb5" width="23%" alt="Chats">
  <img src="https://github.com/user-attachments/assets/536125e4-f175-4b24-95f8-ab15210d7d58" width="23%" alt="Settings">
  <img src="https://github.com/user-attachments/assets/c1e5fe50-210b-46ab-b117-b02d181cb5b0" width="23%" alt="App updates">
  <img src="https://github.com/user-attachments/assets/56123012-1185-498d-a95a-ee0aa63553b0" width="23%" alt="Light theme">
</p>

**9. Unfolded.** When there is room, the chat list and the chat can sit side by side.

<p align="center">
  <img src="https://github.com/user-attachments/assets/fef40144-4888-40db-bf96-6bd03cfa2cde" width="80%" alt="Two panes on an unfolded phone">
</p>

## Your agent's own phone

Beacon can set up an Android phone for your agent on the computer that runs Hermes. The agent uses it for apps, sign-ins and
payments. It is not your phone.

- **What it needs.** A computer that can run a virtual phone (not a small online server), 16 GB of free space, 6 GB of
  free memory (8 GB on a computer without a screen) and Hermes sign-in turned on. Set it up in Settings › Agent phone.
- **Payments ask.** By default the agent asks before it pays or sends; set **Ask before** in Settings › Agent phone to **Every action** to ask before every step. A saved card is only filled after you approve it, and scheduled orders can't use cards from your vault.
- **Linux.** On Linux, restarting Hermes turns the phone off. It starts again the next time it's needed.
- **Removing it.** Remove the phone in Beacon before you uninstall Beacon.

## Manage phones

See and remove linked phones in Settings › Connection, or on the dashboard's **Beacon** tab.

## Restart the Hermes dashboard

An update restarts the Hermes dashboard for you. If Beacon says the dashboard didn't restart, restart it on the computer that runs Hermes:

1. Close the running dashboard (press `Ctrl+C` in its terminal, or stop it in your service manager).
2. Start it again with `hermes dashboard` (`hermes -p <profile> dashboard` for a named profile).

Then open Settings › App updates in Beacon and tap **Try again**.

## Requirements

- Android 10 or later.
- A Hermes Agent dashboard reachable from the phone over HTTPS.
- The Beacon plugin enabled for the device list and Beacon features. Native chat and conversation history work without it;
  voice calls, scheduled posts in threads, projects and What needs you need it.
- A Gemini Live or xAI (Grok) key, in Beacon or in Hermes, if you want voice calls.

## Privacy and security

- Beacon requires an HTTPS dashboard and uses secure WebSockets for live sessions.
- The plugin checks your signed-in Hermes owner and profile before acting.
- A voice provider key entered in Beacon is encrypted on the phone and sent only to the selected provider. A key already in Hermes stays there; Hermes gives Beacon a short-lived pass for the call.
- Voice requests use the active Hermes conversation and its configured model, memory, tools and approvals. The voice provider receives microphone audio and the text Beacon reads aloud; shared camera or screen images go to Hermes.
- Call audio is not retained. Call history is saved as text. Ordinary conversation turns follow Hermes's memory and retention rules; private chats opt out of memory.
- Beacon's call and task retention setting does not remove Hermes conversations, memories or files.
- Beacon checks the public GitHub release for updates on its own, without signing in, so GitHub sees the phone's address.

## Building from source

See [docs/preview.md](docs/preview.md) for the debug preview, stable build and signing information.

## Licensing

Beacon keeps its GPLv3 license (`LICENSE`). Adapted Hermes Relay code keeps its MIT notice
(`licenses/Hermes-Relay-MIT.txt`). The virtual-phone planner adapts OminousIndustries' PhoneDriver under
[Apache 2.0](hermes-plugin/beacon/licenses/PhoneDriver-LICENSE.txt). Android library notices are in `beacon-android/THIRD-PARTY-NOTICES.md`.
