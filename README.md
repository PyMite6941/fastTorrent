# fastTorrent

A self-contained Java CLI app that fetches a file from a GitHub repo, unzips it, and applies AES-256-GCM ("torrent-style") encryption.

## Build & run

Requires JDK 21+.

```bash
# Compile
javac -d out src/fastTorrent/FastTorrent.java

# CLI
java -cp out fastTorrent.FastTorrent <command> [args...]

# GUI (recommended)
java -cp out fastTorrent.FastTorrent gui
```

## Commands

| Command | Usage |
|---------|-------|
| `download` | `download <owner> <repo> <path> [ref] [outFile]` |
| `unzip` | `unzip <zipFile> [outDir] [password]` |
| `encrypt` | `encrypt <file> <password> [outFile]` |
| `decrypt` | `decrypt <file.enc> <password> [outFile]` |
| `list` | `list [dir]` |
| `gui` | Launch the Swing GUI |

## GUI

The GUI (`gui` command) opens a torrent-client-style window:

- **Transfers table** — rows for every download/unzip/encrypt/decrypt job, showing status (queued/active/completed/failed), size, progress, DL/UL speed, start time, and DL/UL/seed times. Rows are color-coded: blue = active, green = completed, red = failed.
- **Stats bar** — active count, completed count, total bytes downloaded/uploaded (updates every second).
- **Log panel** — timestamped log of all operations.
- **File menu / toolbar** — Download from GitHub, Unzip, Encrypt, Decrypt, Clear Completed, Exit. Each action opens a `JFileChooser` file-chooser popup so you can pick a file/folder, plus dialogs for passwords and output paths.
- Selecting a file/folder uses a native file-chooser popup; GitHub downloads prompt for owner/repo/path/ref in a dialog.

## Performance

- **Streaming download** — public files stream directly to disk via `raw.githubusercontent.com` (no full-buffer copy), with GitHub REST API fallback for private repos.
- **Parallel unzip** — entries are extracted concurrently using a thread pool sized to your CPU cores, with parent directories pre-created up front. Non-encrypted entries use a direct stream-to-file fast path; encrypted entries are decrypted in memory before writing.
- **AES-256-GCM** encryption with PBKDF2WithHmacSHA256 key derivation (65,536 iterations, random salt + IV per file).


## Examples

Download a file from GitHub:
```bash
java -cp out fastTorrent.FastTorrent download facebook react README.md main
```

Unzip a downloaded archive (with optional password for encrypted zip entries):
```bash
java -cp out fastTorrent.FastTorrent download facebook react build/app.zip main app.zip
java -cp out fastTorrent.FastTorrent unzip app.zip ./out mypassword
```

Encrypt a file with AES-256-GCM (PBKDF2 key derivation, random salt + IV):
```bash
java -cp out fastTorrent.FastTorrent encrypt document.pdf supersecret
# produces document.pdf.enc
```

Decrypt it back:
```bash
java -cp out fastTorrent.FastTorrent decrypt document.pdf.enc supersecret
# produces document.pdf.dec
```

List downloaded files:
```bash
java -cp out fastTorrent.FastTorrent list downloads
```

## "Torrent encryption"

Encrypted files use **AES-256-GCM** authenticated encryption:
- Key derived from the password via **PBKDF2-HMAC-SHA256** (65,536 iterations, random 16-byte salt)
- Random 12-byte IV per file
- 128-bit GCM authentication tag

File layout: `[16-byte salt][12-byte IV][ciphertext][16-byte tag]`

This mirrors the authenticated-encryption pattern used to protect torrent payloads before sharing.

## Environment

- `GITHUB_TOKEN` — optional GitHub personal access token; raises API rate limits and enables private-repo access.

## Notes

- Downloads are stored in `./downloads` by default.
- Public repos work without a token via `raw.githubusercontent.com`; the GitHub REST Contents API is used as a fallback.
- No external dependencies — pure JDK.
