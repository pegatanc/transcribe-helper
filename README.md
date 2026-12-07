<p align="center">
  <img src="docs/tray-icon.png" width="96" alt="Transcribe Helper icon">
</p>

<h1 align="center">Transcribe Helper</h1>

<p align="center">
  <b>Copy a paragraph by hand without losing your place.</b><br>
  Your phone watches the notebook. A second device (tablet, laptop, another phone) shows the next word to write.
</p>

<p align="center">
  <img alt="Windows" src="https://img.shields.io/badge/host-Windows-0078D4?logo=windows&logoColor=white">
  <img alt="Node.js" src="https://img.shields.io/badge/Node.js-24-5FA04E?logo=nodedotjs&logoColor=white">
  <img alt="Model" src="https://img.shields.io/badge/model-Jev%20(System%20One)-6E40C9">
  <img alt="Latency" src="https://img.shields.io/badge/median%20read-0.2%20s-2EA043">
  <img alt="Languages" src="https://img.shields.io/badge/handwriting-English%20%7C%20Espa%C3%B1ol-F0883E">
</p>

---

<table>
  <tr>
    <th width="50%">📱 What the phone sees</th>
    <th width="50%">📺 What the second device shows</th>
  </tr>
  <tr>
    <td><img src="docs/handwriting.jpg" alt="Messy pencil cursive: Find the time taken from"></td>
    <td><img src="docs/display.png" alt="Display page showing the next word, taken, in large letters"></td>
  </tr>
  <tr>
    <td align="center"><sub>Real frame from a test clip: pencil, cursive, hand in the way.</sub></td>
    <td align="center"><sub>The word you're on, big. Words before and after, small.</sub></td>
  </tr>
</table>

## ✨ Features

- **Reads messy cursive** in English and Spanish, from any angle, even with your hand in the frame.
- **Fast**: about **0.2 s** per reading, two photos in flight, so the display keeps up with your pen.
- **Never jumps backwards on its own.** It only moves forward when it's confident; **Back / Next** fix it by hand.
- **Free by default**: uses Jev's free tier, no API key, no account.
- **No app to install on the phone or second device**: both are just web pages.
- **Flashlight button** on the phone page for dim rooms.
- **Windows tray app** that runs everything, with a settings window and *Start with Windows*.

## 🧠 How it works

```mermaid
flowchart LR
    P["📱 Phone<br/>camera page"] -- "photo of the notebook<br/>(1568 px JPEG, 2 in flight)" --> S["💻 Windows PC<br/>server.js"]
    S -- "photo + numbered words<br/>one Choice question" --> J["🧠 Jev<br/>decision model"]
    J -- "“the copy ends after word 3”<br/>+ probability" --> S
    S -- "live update (SSE)" --> I["📺 Second device<br/>next-word page"]
```

The app doesn't transcribe your handwriting. It asks [Jev](https://typesafe.ai), a *decision* model, one multiple-choice question per photo: **"Which word does the handwritten copy end after?"** The options are the words around your current position, plus *nothing written yet* and *hand is hiding it*. Jev answers with a probability for each, so the app can hold still when it's unsure. Because you already supplied the paragraph, the exact next word, accents included, always comes from your text, never from a guess.

## 📊 Tested on a real clip

19-second clip of pencil cursive, read once per second (`node bench.js`):

| Seconds | 0–2 | 3–5 | 6–7 | 8–9 | 10–11 | 12–13 | 14+ |
|---|---|---|---|---|---|---|---|
| **Display shows** | Find | the | time | taken | from | the | sample |

All seven words appeared in order, with **median 201 ms**, max 462 ms per reading, at **$0** cost. Two misses, both harmless: one word showed about half a second early, and once, while the hand covered the line, Jev said "nothing written", which the forward-only rule ignored.

## 🚀 Quick start

**You need:** a Windows PC with [Node.js](https://nodejs.org) 24, plus a phone and a second device with a browser (tablet, laptop, another phone) on the same network (or on [Tailscale](https://tailscale.com)).

```powershell
git clone https://github.com/pegatanc/transcribe-helper
cd transcribe-helper
npm install
app\build.cmd                      # builds "Transcribe Helper.exe" (uses the C# compiler built into Windows)
& ".\Transcribe Helper.exe"        # green T appears in the tray; the server is running
```

1. **Second device:** open the display page (tray icon → *Open display page*), paste your paragraph, tap **Start**.
2. **Phone:** open the phone page (tray icon → *Copy phone link*), tap **Start camera**, point it at the notebook.
3. Write. The display follows along.

### Android camera app

The [native Android companion](android/README.md) replaces the phone camera web page. The iPad or second device still uses the display page, and the Windows server is unchanged.

> [!TIP]
> No tray app? `npm start` runs just the server and prints both addresses.

### 🔒 Reaching it from your devices

| Option | How | Certificate warning |
|---|---|---|
| **Tailscale** (recommended) | `tailscale serve --bg https+insecure://localhost:8443`, then open `https://<your-pc>.<tailnet>.ts.net/` and `/phone` | None, real certificate |
| **Same Wi-Fi** | open `https://<pc-ip>:8443/` and `/phone`; allow port 8443 in Windows Firewall on private networks | Once per device |

Phones only allow the camera on HTTPS pages, so the server makes its own certificate the first time it runs.

## 🖥️ Tray app

<p>
  <img src="docs/settings.png" width="424" alt="Settings window: model, TypeSafe key, Anthropic key, Start with Windows" align="right">
</p>

Right-click the **T** in the hidden-icons area:

- **Open display page**, **Copy phone link**
- **Start / Stop / Restart server**: green = running, grey = stopped; restarts itself after a crash
- **Settings…**
  - **Model**: Jev free · Jev with a TypeSafe key · Claude Opus
  - **API keys**: saved to `.env`, never shown again
  - **Start with Windows**
- **Open log**, **Quit**

<br clear="right">

## ⚙️ Models

| Model | Key | Notes |
|---|---|---|
| `jev-1.13-free` | none | Default. Free through OpenCode Zen ([limited-time offer](https://opencode.ai)). |
| `jev-latest` | `TYPESAFE_API_KEY` | Jev 1.14 from [TypeSafe](https://typesafe.ai), $0.042 per million input tokens. |
| `claude-opus-5-5` | `ANTHROPIC_API_KEY` | Slower (seconds per reading); kept for comparison. |

Set them in the tray's **Settings**, or in a `.env` file next to `server.js`:

```ini
MODEL=jev-latest
TYPESAFE_API_KEY=...
```

## 🧪 Testing

```powershell
node bench.js clip.mp4 "the exact text you copied" [model]   # replay a recording, one frame per second
node test.js                                                 # checks the forward-only logic
```

## 📁 Project layout

```
server.js          HTTPS server: pages, photo intake, live updates to the display
recognize.js       asks Jev (or Claude) how far the copy has got; forward-only position logic
public/display.html  next-word display, paste box, Back / Next
public/phone.html  camera, flashlight, sends photos
app/               Windows tray app (C#, built with app\build.cmd)
bench.js, test.js  clip replay and logic check
```

## 🔐 Privacy

Photos of your notebook go to the selected model's service (Jev via OpenCode Zen or TypeSafe, or Anthropic). Nothing else leaves your network. The free Jev tier doesn't state how it handles inputs, so don't copy anything private with it.
