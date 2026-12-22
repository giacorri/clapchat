# Running the companion server

The server is one Docker image with ffmpeg inside. It needs a folder for its data, a folder for media that the
editing backend can also read, and network access to the backend.

```sh
cd deploy && cp .env.example .env && docker compose up -d
docker logs clapchat      # pairing QR code and the manual address/token
```

## Settings

| Variable | Default | Meaning |
|---|---|---|
| `CLAPCHAT_PUBLIC_URLS` | — | Every address the phone may use, comma separated (home network first, then VPN); all go into the pairing QR code |
| `CLAPCHAT_PUBLIC_URL` | — | A single address; kept for 0.1 setups and merged with `CLAPCHAT_PUBLIC_URLS` |
| `CLAPCHAT_DETECT_ADDRESSES` | `false` | Also offer the private and VPN (100.64.0.0/10) addresses of this machine; useful outside Docker |
| `CLAPCHAT_TOKEN` | generated | Bearer token; when empty, one is generated into `<data>/token` (mode 600) |
| `CLAPCHAT_HOST` / `CLAPCHAT_PORT` | `0.0.0.0` / `8790` | Listen address |
| `CLAPCHAT_DATA_DIR` | `data` | Projects, uploads, proxies, exports |
| `CLAPCHAT_MEDIA_DIR` | `<data>/media` | Original media; must be readable by the backend |
| `CLAPCHAT_PROXY_SHORT_SIDE` | `540` | Preview proxy size |
| `CLAPCHAT_PROXY_ENCODER` | `cpu` | `cpu` (libx264) or `nvenc` (NVIDIA GPU, needs the NVIDIA container runtime) |
| `CLAPCHAT_MAX_UPLOAD_BYTES` | — | Largest single upload, if you want a cap; without one a file is taken when it fits on the disk |
| `CLAPCHAT_DISK_RESERVE_BYTES` | 2 GiB | Space that uploads and the parts cut for a render always leave free |
| `CLAPCHAT_LINK_ROOTS` | — (off) | Folders, comma separated, whose files can be used [where they are](#originals-used-where-they-are) |
| `CLAPCHAT_LIGHT_COPIES` | — | How your camera names the small copy beside a video, e.g. `VID_*.mp4=LRV_*.lrv`; comma separated |
| `CLAPCHAT_FFMPEG` / `CLAPCHAT_FFPROBE` | on `PATH` | Tool paths |
| `CLAPCHAT_BACKEND` | `openchatcut` | `openchatcut` or `none` (editing only, no export) |
| `CLAPCHAT_LOG_LEVEL` | `INFO` | Log level |
| `CLAPCHAT_TOOLS_ENCODER` | `CLAPCHAT_PROXY_ENCODER` | Encoder for files the tools write: `cpu` (libx264) or `nvenc` |
| `CLAPCHAT_TOOLS_NICE` | `19` | Niceness of the tools' ffmpeg and Python processes; `off` for normal priority |
| `CLAPCHAT_TOOLS_THREADS` | CPU cores (max 8) | Parallel slow-motion workers and speech-recognition threads |
| `CLAPCHAT_TOOLS_STALL_SECONDS` | `600` | A tool or a fast export is stopped when [nothing of it has moved](#how-long-and-how-large) for this long |
| `CLAPCHAT_PYTHON` | `python3` (image: `/opt/venv/bin/python`) | Python with the packages of `server/tools/requirements.txt` |
| `CLAPCHAT_AI_HELPER` | bundled | Path of `clapchat_ai.py`, to run a modified copy |
| `CLAPCHAT_WHISPER_MODEL` | `small` | faster-whisper model (`tiny`, `base`, `small`, `medium`, `large-v3`) or a local model folder |
| `CLAPCHAT_WHISPER_DEVICE` | `cpu` | `cpu` or `cuda` (see below) |
| `CLAPCHAT_WHISPER_COMPUTE_TYPE` | `int8` | `int8` on CPU; `float16` or `int8_float16` on a GPU |
| `CLAPCHAT_MODELS_DIR` | `HF_HOME` (image: `/data/models`) | Where speech models are downloaded on first use |
| `CLAPCHAT_RIFE_BIN` | — | `rife-ncnn-vulkan` binary: slow motion through RIFE instead of ffmpeg's `minterpolate` |
| `CLAPCHAT_RIFE_MODEL` | `rife-v4.6` next to the binary | RIFE model folder |
| `CLAPCHAT_RIFE_GPU` | auto | Vulkan GPU id for RIFE (`-1` for CPU) |
| `CLAPCHAT_RNNOISE_MODEL` | — | RNNoise model (`.rnnn`): adds ffmpeg's `arnndn` speech denoiser to Clean sound |
| `CLAPCHAT_STABILIZE_FFMPEG` | `CLAPCHAT_FFMPEG` | An ffmpeg built with `libvidstab`, when the main one lacks it (Homebrew: `ffmpeg-full`) |
| `CLAPCHAT_MATTE_MODEL` | downloaded | Robust Video Matting ONNX file for Remove background; by default fetched once into `<models>/rvm` and checked by SHA-256 |
| `CLAPCHAT_PERSON_MODEL` | downloaded | YOLOX-tiny ONNX file for Reframe; by default fetched once into `<models>/yolox` and checked by SHA-256 |
| `CLAPCHAT_MATTE_DEVICE` | `auto` | `auto` (CUDA, then Core ML, then CPU, whichever onnxruntime offers), `cuda`, `coreml` or `cpu` |
| `CLAPCHAT_FIX_KEEP_HOURS` | `24` | How long a stabilized or cut-out file no clip uses is kept before it is deleted |
| `OPENCHATCUT_URL` | `http://openchatcut:5199` | OpenChatCut as seen from the server |
| `OPENCHATCUT_MCP_PATH` | `/api/external-mcp/mcp` | External MCP path |
| `OPENCHATCUT_MCP_TOKEN` | — | External MCP token configured in OpenChatCut |
| `OPENCHATCUT_MEDIA_DIR` | — | Where OpenChatCut sees `CLAPCHAT_MEDIA_DIR` (inside its `AGENT_IMPORT_ROOTS`) |
| `OPENCHATCUT_HOST_HEADER` | — | Host header to send when OpenChatCut only accepts its own host name |
| `OPENCHATCUT_STALL_SECONDS` | `1800` | A render is stopped when it has not moved for this long |

## Home and away: several addresses
Give the server every address it can be reached on, for example its home network address and its VPN name:

```sh
CLAPCHAT_PUBLIC_URLS=http://192.168.1.10:8790,http://my-server.my-tailnet.ts.net:8790
```

The pairing QR code carries all of them. The app tries them in parallel with short timeouts and keeps the
one that answers, preferring the last one that worked and then home addresses. When the phone changes
network (home Wi-Fi to mobile data) it picks again on its own, and uploads resume on the new address from
the byte the server already has. The dot in the top bar says which one is in use: home, remote or offline.
The server also lists its addresses in `/api/info`, so phones paired with one address learn the others.

### HTTPS (optional)
Behind a reverse proxy such as Traefik with a certificate from a private CA (mkcert), put the `https://`
address in the list. Android trusts a user-installed CA only for apps that opt in, so the phone needs the
CA installed **and** a build whose network security config trusts user CAs; plain HTTP on the home
network and a VPN (WireGuard, Tailscale) is the simpler and equally private default.

## Server tools
The app's Reverse, Flip, Freeze frame, Clean sound, Slow motion, Cut silences, Captions, Reframe, Stabilize and
Remove background run on the server (`server/.../tools/`). Each request becomes a job (`POST /api/v1/projects/{id}/tools`, then
`GET /api/v1/tools/{job}`); the server reads the project but never changes it: the app applies the result as one
undoable edit. Jobs run one at a time at low priority and are kept in `<data>/tools`; files they make are new
assets in the media folder, with proxies like uploads, and the same request made again reuses them.

- **ffmpeg only, always available**: reverse, flips, freeze frame, clean sound (`afftdn`, plus `arnndn` with
  `CLAPCHAT_RNNOISE_MODEL`), slow motion (`minterpolate`, or RIFE with `CLAPCHAT_RIFE_BIN`), cut silences.
- **Python helper** (`server/tools/clapchat_ai.py`): captions and filler words with faster-whisper, reframe with
  [YOLOX-tiny](https://github.com/Megvii-BaseDetection/YOLOX) (Apache-2.0 ONNX, 20 MB, downloaded once into
  `<models>/yolox`) through onnxruntime, on the clip's preview copy: the main person, else the best still view. The server runs `clapchat_ai.py check` at startup
  and lists in `/api/v1/info` only the tools that work. The Docker image ships it ready; outside Docker run
  `server/tools/setup-venv.sh` and point `CLAPCHAT_PYTHON` at `server/tools/.venv/bin/python`.
- **Picture fixes** (Stabilize, Remove background): one file per source, window and look, always made from the
  clip's own file, so a second fix never stacks on the first and Off is the original again. Stabilize is ffmpeg
  `vidstabdetect` + `vidstabtransform` (needs an ffmpeg with `libvidstab`: Debian's has it, Homebrew's `ffmpeg` does
  not, so point `CLAPCHAT_STABILIZE_FFMPEG` at `ffmpeg-full`). Its Subject choice (`clapchat_ai.py lock`) needs the
  Python helper's OpenCV instead, and `/api/v1/info` says so in `holdsSubject`: each frame is aligned to the picked box
  (position, tilt and size), then moved so the box stays put and whole, with the least zoom that hides the edges. Where the subject itself
  crosses an edge of the shot, the result may show up to 4 % past it (`LOCK_OVER`), filled with the last line. It keeps a small
  grey copy of the frames in the job's work folder (up to 0.5 MB a frame) until it ends. Remove background runs
  [Robust Video Matting](https://github.com/PeterL1n/RobustVideoMatting) (MobileNetV3, fp32 ONNX, 15 MB, **GPL-3.0**,
  compatible with this project's AGPL-3.0) through onnxruntime. Its other choice, what stands still
  (`clapchat_ai.py still`, `keep` in the recipe), needs only OpenCV, and `/api/v1/info` says so in `keepsStill`. Over a
  moving background a pixel changes by as much as the background shows through it, so opacity and clean colour come out
  of the changes over time, once those of the light are taken out; frames are read one at a time (about 1 GB at 720p and
  2 GB at 1440x1920). A shot where nothing moves, or nothing stays, is refused with a plain message. "Nothing behind" is a ProRes 4444 `.mov` with alpha
  (about 19 MB per second at 1080p) that OpenChatCut imports as a transparent clip; blur and
  colour are ordinary MP4s. A fix job can be stopped (`DELETE /api/v1/tools/{job}`): its process and partial file go.
  Fixed files no clip uses are deleted after `CLAPCHAT_FIX_KEEP_HOURS`, checked after each job and every hour.
- The first caption job downloads the Whisper model (`small`: about 480 MB) into `CLAPCHAT_MODELS_DIR`.
- **NVIDIA GPU**: `CLAPCHAT_TOOLS_ENCODER=nvenc` encodes on the GPU. `CLAPCHAT_WHISPER_DEVICE=cuda` with
  `CLAPCHAT_WHISPER_COMPUTE_TYPE=float16` runs speech recognition on it; that needs the NVIDIA container runtime and
  the CUDA 12 cuBLAS and cuDNN 9 libraries in the Python environment
  (`/opt/venv/bin/pip install nvidia-cublas-cu12 nvidia-cudnn-cu12` and their `lib` folders on `LD_LIBRARY_PATH`).
  Slow motion through ffmpeg is CPU-only and takes minutes for a 1080p clip; RIFE on a GPU takes seconds.

## The agent in the app
The Agent button in the editor opens a chat: you ask ("make the second clip twice as fast"), an agent on the
server opens the project, edits it with Clapchat's own MCP tools (the same ones at `/mcp`) and the phone shows the
changes as they are saved. The agent's brain is one of these, picked by `CLAPCHAT_AGENT`
(`codex`, `claude`, `api` or `off`); unset, the server uses the first that is installed and logged in, in that
order, and if one fails a message before doing anything (no credits, expired login) the next one takes it and the
failing one is skipped for 10 minutes.

| Brain | Needs | One-time setup on the server machine |
|---|---|---|
| `codex` | Codex CLI, the owner's ChatGPT plan | `codex login` |
| `claude` | Claude Code, the owner's Claude plan | `claude`, then `/login` |
| `api` | an Anthropic API key, paid per use | `ANTHROPIC_API_KEY=...` in the server's private `.env` |

The CLIs run as child processes of the server (`codex exec`, `claude -p`) in an empty folder, with Clapchat's MCP
server as their only tool: no shell, files or web. The server token reaches them in an environment variable,
never on the command line. Each run tags its writes with the chat turn (`Clapchat-Turn` header), so the app can
group them and undo a whole answer; a turn can edit only the project its chat belongs to. Without any brain the
chat says how to set one up. The Docker image has no CLI installed: there, use `api`, or run the server outside
Docker. Voice messages are transcribed with the same Whisper helper as captions.

| Variable | Default | What it does |
|---|---|---|
| `CLAPCHAT_AGENT` | first available | `codex`, `claude`, `api` or `off` |
| `CLAPCHAT_AGENT_MODEL` | each brain's own (`sonnet` for Claude Code, `claude-sonnet-5-5` for the API) | Model name passed to the brain |
| `CLAPCHAT_AGENT_TIMEOUT_SECONDS` | `300` | A turn running longer is stopped; the changes saved before stay |
| `CLAPCHAT_AGENT_MAX_TURNS` | `30` | Most model round trips per message (Claude Code and the API; Codex has no such limit, the timeout bounds it) |
| `CLAPCHAT_AGENT_MCP_URL` | from the listen address | Where the CLI reaches `/mcp`, e.g. behind a proxy |
| `CLAPCHAT_CODEX` / `CLAPCHAT_CLAUDE` | searched | Path of the CLI; by default searched on `PATH` and in `~/.local/bin`, `~/.local/node/bin`, `/opt/homebrew/bin`, `/usr/local/bin` |
| `ANTHROPIC_API_KEY` / `ANTHROPIC_BASE_URL` | — | Key (and endpoint) for the `api` brain |

Routes: `GET /api/v1/projects/{id}/agent` (chat and status), `POST .../agent/messages` (`{"text": ...}`) and
`POST .../agent/voice` (the recording as the body) answer with server-sent events (`turn`, `heard`, `text`,
`tool`, `edit`, `done` or `error`), `POST .../agent/stop`, and `GET /api/v1/projects/{id}/changes?since=<revision>`
for who wrote each revision (docs/AGENT-VISUALS.md §1.6).

## Originals used where they are

Long camera files on a disk of the server's machine need not be uploaded or copied. Name their folders in
`CLAPCHAT_LINK_ROOTS` (real paths, not links to them), then:

```sh
curl -X POST -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" \
  -d '{"path": "/mnt/camera/VID_0001.mp4"}' http://localhost:8790/api/v1/assets/link
```

In the app, **Originals** in the editor's toolbar shows those folders and adds a video from them. It reads
`GET /api/v1/originals?path=<folder>` (without a path: the allowed folders) and draws each video from its light copy when
there is one. The answer of `link` is an asset like any other: wait for its `state` to be `ready`, then use its id in a project. Linking the
same file again gives the same asset. Only files whose real path, links resolved, is inside those folders are taken.

- **The original is only read.** The media folder holds a symbolic link; deleting the project or the asset deletes the
  link and the files made from it, never the original.
- **Work follows the length of the edit.** Exports and the tools read the seconds a clip plays. OpenChatCut gets those
  parts copied without re-encoding into the media folder (`<asset>.window-*`), so it needs no access to the original's
  folder. They are replaced at the next export and go with the asset.
- **The preview** needs the whole file once. With `CLAPCHAT_LIGHT_COPIES`, the camera's small copy makes a first preview
  sooner, when its sound shows it is in step with the original; the preview made from the original then takes its place.
- **Disk unplugged:** the preview still plays; exports and tools say which original is missing. An asset still being
  prepared waits and goes on when the disk is back.
- **macOS** asks once, on the Mac's own screen, whether the server's Java may read a removable disk. Until someone
  answers, the asset says that the disk does not answer.
- **Docker:** mount the folder into the container (read-only is enough) and give its path there.

## How long and how large
Clips, tools and exports have no longest length. What decides is measured:

- **Time.** The app asks `POST /api/v1/projects/{id}/tools/estimate` what a tool would take; from half a minute on it says
  so and waits for a yes. The guess starts from a desktop computer's speed and follows what this server's jobs really
  took (`<data>/tool-costs.json`). A job says how long is left and can always be stopped.
- **Space.** A tool is refused only when its files would not leave 2 GiB free on the disk; the message says how much to free.
- **Memory.** The [fast export](ARCHITECTURE.md#fast-export) opens as many clips at once as a quarter of the free memory holds.
- **Stuck work.** A job is stopped when nothing of it moves (no frame, no byte, no processor time), however long it has
  been running.

## Pairing again
`docker exec clapchat /opt/clapchat/bin/clapchat-server pair` prints the QR code again; add
`--png /data/pair.png` to write it as an image. To revoke access, delete
`<data>/token` and restart: every phone has to pair again.

## Security
Run it on a home network or VPN, or behind an HTTPS reverse proxy. See [SECURITY.md](../SECURITY.md).

## Fast export

Simple edits are exported by the server's own FFmpeg, several times faster ([what it covers](ARCHITECTURE.md#fast-export)).
`CLAPCHAT_FAST_EXPORT=false` sends every export to the configured renderer. On a Mac, large clips are decoded by the hardware.
