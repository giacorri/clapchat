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
| `CLAPCHAT_MAX_UPLOAD_BYTES` | 8 GiB | Largest single file |
| `CLAPCHAT_FFMPEG` / `CLAPCHAT_FFPROBE` | on `PATH` | Tool paths |
| `CLAPCHAT_BACKEND` | `openchatcut` | `openchatcut` or `none` (editing only, no export) |
| `CLAPCHAT_LOG_LEVEL` | `INFO` | Log level |
| `CLAPCHAT_TOOLS_ENCODER` | `CLAPCHAT_PROXY_ENCODER` | Encoder for files the tools write: `cpu` (libx264) or `nvenc` |
| `CLAPCHAT_TOOLS_NICE` | `19` | Niceness of the tools' ffmpeg and Python processes; `off` for normal priority |
| `CLAPCHAT_TOOLS_THREADS` | CPU cores (max 8) | Parallel slow-motion workers and speech-recognition threads |
| `CLAPCHAT_TOOLS_TIMEOUT_SECONDS` | `3600` | Longest a single tool step may take |
| `CLAPCHAT_REVERSE_MAX_SECONDS` | `60` | Longest clip window that can be reversed |
| `CLAPCHAT_SLOWMO_MAX_SECONDS` | `15` | Longest clip window that can be slowed down |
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
| `OPENCHATCUT_URL` | `http://openchatcut:5199` | OpenChatCut as seen from the server |
| `OPENCHATCUT_MCP_PATH` | `/api/external-mcp/mcp` | External MCP path |
| `OPENCHATCUT_MCP_TOKEN` | — | External MCP token configured in OpenChatCut |
| `OPENCHATCUT_MEDIA_DIR` | — | Where OpenChatCut sees `CLAPCHAT_MEDIA_DIR` (inside its `AGENT_IMPORT_ROOTS`) |
| `OPENCHATCUT_HOST_HEADER` | — | Host header to send when OpenChatCut only accepts its own host name |
| `OPENCHATCUT_EXPORT_TIMEOUT_SECONDS` | `3600` | Longest render to wait for |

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
The app's Reverse, Flip, Freeze frame, Clean sound, Slow motion, Cut silences, Captions and Reframe run on the
server (`server/.../tools/`). Each request becomes a job (`POST /api/v1/projects/{id}/tools`, then
`GET /api/v1/tools/{job}`); the server reads the project but never changes it: the app applies the result as one
undoable edit. Jobs run one at a time at low priority and are kept in `<data>/tools`; files they make are new
assets in the media folder, with proxies like uploads, and the same request made again reuses them.

- **ffmpeg only, always available**: reverse, flips, freeze frame, clean sound (`afftdn`, plus `arnndn` with
  `CLAPCHAT_RNNOISE_MODEL`), slow motion (`minterpolate`, or RIFE with `CLAPCHAT_RIFE_BIN`), cut silences.
- **Python helper** (`server/tools/clapchat_ai.py`): captions and filler words with faster-whisper, reframe with
  OpenCV (faces, then people, then motion, then visual saliency). The server runs `clapchat_ai.py check` at startup
  and lists in `/api/v1/info` only the tools that work. The Docker image ships it ready; outside Docker run
  `server/tools/setup-venv.sh` and point `CLAPCHAT_PYTHON` at `server/tools/.venv/bin/python`.
- The first caption job downloads the Whisper model (`small`: about 480 MB) into `CLAPCHAT_MODELS_DIR`.
- **NVIDIA GPU**: `CLAPCHAT_TOOLS_ENCODER=nvenc` encodes on the GPU. `CLAPCHAT_WHISPER_DEVICE=cuda` with
  `CLAPCHAT_WHISPER_COMPUTE_TYPE=float16` runs speech recognition on it; that needs the NVIDIA container runtime and
  the CUDA 12 cuBLAS and cuDNN 9 libraries in the Python environment
  (`/opt/venv/bin/pip install nvidia-cublas-cu12 nvidia-cudnn-cu12` and their `lib` folders on `LD_LIBRARY_PATH`).
  Slow motion through ffmpeg is CPU-only and takes minutes for a 1080p clip; RIFE on a GPU takes seconds.

## Pairing again
`docker exec clapchat /opt/clapchat/bin/clapchat-server pair` prints the QR code again; add
`--png /data/pair.png` to write it as an image. To revoke access, delete
`<data>/token` and restart: every phone has to pair again.

## Security
Run it on a home network or VPN, or behind an HTTPS reverse proxy. See [SECURITY.md](../SECURITY.md).
