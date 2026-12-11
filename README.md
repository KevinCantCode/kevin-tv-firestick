# Kevin TV for Fire TV

The Kevin TV web app (`~/Downloads/KevinTV 2`) as a standalone Fire TV Stick app. Same screens — it shows the
web app's own HTML/CSS/JS — with the Python server's job done inside the app and video played by a native player.

## Build and install

    ./build.sh                  # -> KevinTV.apk   (catalog + login come from ~/Downloads/KevinTV 2, or pass another folder)
    ./install.sh 192.168.1.42   # the stick's IP; needs ADB Debugging switched on (see the top of install.sh)

No computer is needed once it's installed. The APK contains your provider login (from `config.json`): don't share it.
Everything needed to build (JDK, Android SDK, Gradle, a TV emulator) lives in `.toolchain/` (about 13 GB, mostly the TV emulator; delete it to
reclaim the space, nothing is installed system-wide).

**New catalog:** drop the new `catalog.json.gz` into the web app's `data/` folder, then `./build.sh` and
`./install.sh` again. Profiles, My List and Continue Watching on the stick are kept.

## Remote

| Button | Browsing | While watching |
|---|---|---|
| D-pad | move | Left/Right skip 10 s. Down goes to the progress bar: there Left/Right scrub (hold to go faster) and playback jumps when you let go. Down again reaches the buttons (play, CC for subtitles (off until you pick one), Next Episode); Up reaches the back arrow |
| Select | open / press; on a text box it opens the keyboard | pause / play |
| Back | close what's open, previous page, then exit | stop and go back |
| Play/Pause, Rewind, Fast-forward | | pause / play, skip 30 s |
| Menu | profile menu | |

## How it's put together

- `app/src/main/assets/web/` — the web app's front end. `style.css` is untouched; `tv.css` adds the TV-only rules;
  `app.js` is the web app's script with the changes marked `TV:` (native player, remote control, on-screen keyboard).
- `tools/build_catalog.py` — turns `catalog.json.gz` into the SQLite file the app ships with (the stick has 1 GB of
  RAM, too little to hold the 50 MB catalog in memory the way the Python server does).
- `app/src/main/java/com/kevintv/firetv/`
  - `MainActivity` — the page in a transparent WebView on top of the video; answers the page's `/api` and `/img`
    requests in-process; remote buttons.
  - `Api`, `Catalog` — the same endpoints and orderings as `server.py`, as SQL queries.
  - `Epg` — TV guide from the provider every 12 hours. `Profiles` — same `profiles.json` format as the web app.
  - `PlayerController` — ExoPlayer (Media3) plus FFmpeg audio decoders; plays MKV/AVI/TS straight from the provider.
  - `Images` — poster cache. `Config` — provider login.

Differences from the web version: no "Open in VLC", fullscreen or mute buttons, no TMDB link (nothing on the stick to
open it with), and profiles/progress are stored on the stick, separate from the computer's.
