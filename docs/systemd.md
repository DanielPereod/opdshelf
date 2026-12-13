# Run OPDShelf as a systemd user service

Download `SHA256SUMS` and the archive for your CPU from the **same** [stable release](https://github.com/DanielPereod/opdshelf/releases/latest). Choose `amd64` for `x86_64` or `arm64` for `aarch64`. The archive contains a single executable with the web panel embedded. Install `poppler-utils` and `libarchive-tools` for PDF covers and comic support.

Run these commands in the download directory, changing the archive name for ARM64.

```bash
archive=opdshelf-linux-amd64.tar.gz
grep -F "  $archive" SHA256SUMS | sha256sum --check - &&
  mkdir -p ~/.local/bin ~/Books ~/.config/systemd/user &&
  tar -xzf "$archive" -C ~/.local/bin opdshelf
```

Save the following as `~/.config/systemd/user/opdshelf.service`. Adjust `BOOKS_DIR` to your library. The service runs as your account and stores settings and progress separately from the books.

```ini
[Unit]
Description=OPDShelf library server

[Service]
ExecStart=%h/.local/bin/opdshelf
Environment=HOST=127.0.0.1
Environment=BOOKS_DIR=%h/Books
Environment=DATA_DIR=%h/.local/share/opdshelf
Restart=on-failure

[Install]
WantedBy=default.target
```

```bash
systemctl --user daemon-reload
systemctl --user enable --now opdshelf
```

Open [the panel](http://127.0.0.1:3000/admin). This example listens only on localhost. Before allowing network access, set both `ADMIN_USERNAME` and `ADMIN_PASSWORD` in a private [environment file](../README.md#configuration) referenced by `EnvironmentFile=%h/.config/opdshelf.env` under `[Service]`. Reload and restart after changing the unit. To keep the service running after logout, enable lingering with `loginctl enable-linger "$USER"`.

To upgrade, stop the service with `systemctl --user stop opdshelf`, verify and extract the new archive as above, then run `systemctl --user start opdshelf`. Compare **Settings → About** with the release tag. Check logs with `journalctl --user -u opdshelf`.
