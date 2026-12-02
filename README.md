# Transcribe helper

Phone camera watches your notebook. iPad shows the next word to write.

## Run

1. Nothing to set up: with no key it uses OpenCode Zen's free `jev-1.13-free` (keyless, limited-time offer).
   If that ends, put a paid TypeSafe key in a file named `.env` in this folder: `TYPESAFE_API_KEY=...`
   (Optional, only to compare: `ANTHROPIC_API_KEY=sk-ant-...` and `MODEL=claude-opus-5-5`.)
2. `npm install` (once), then `npm start`.
3. Open the printed **iPad** address in Safari on the iPad, and the **Phone** address in Chrome on the phone.
   Both show a certificate warning the first time: tap *Advanced / Show details → proceed*.
   Windows may ask to allow Node through the firewall: allow it on private networks.
4. On the iPad paste the paragraph and tap **Start**. On the phone tap **Start camera**.

**With Tailscale (easier):** run once `tailscale serve --bg https+insecure://localhost:8443`, turn Tailscale on on the phone and iPad, and open
`https://<your-pc>.<your-tailnet>.ts.net/` (iPad) and `.../phone` (phone); `tailscale serve status` prints the address. Real certificate, no warnings, no firewall rule; only your tailnet can reach it.
Stop sharing with `tailscale serve --https=443 off`.

## Windows tray app

`app\build.cmd` builds `Transcribe Helper.exe` into this folder with the C# compiler built into Windows (nothing to install). Run it instead of `npm start`:
a green **T** in the taskbar's hidden-icons area (grey when stopped) runs the server and restarts it if it crashes (output in `server.log`).

- **Open iPad page** (or double-click the icon), **Copy phone link**
- **Start / Stop / Restart server**, **Open log**, **Quit**
- **Settings…**: model (Jev free / Jev with TypeSafe key / Claude), API keys (stored in `.env`, never shown), **Start with Windows** (a normal per-user startup entry)

The iPad only moves forward when the model is confident. Use **Back / Next** to fix it.

## Test against a recorded clip

`node bench.js clip.mp4 "the exact text you copied" [model]`

Default model `jev-1.13-free`, or `jev-latest` when a TypeSafe key is set (Jev: one Choice question per frame, "the copy ends after word N"). Pass `claude-opus-5-5` as the model to compare; set `MODEL=...` in `.env` to use it live.

`node test.js` checks the forward-only logic.
