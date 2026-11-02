# Screenshot sharing (Kindle -> lab -> phone)

The Kindle takes screenshots with KOReader's built-in screenshoter; this service
makes them visible to the phone without a cable. It runs on the lab, next to
CWA, as a stdlib-only Python process.

## Why a shared token instead of Cloudflare Access

The Kindle plugin has no Cloudflare Access credentials, and putting a service
token on the device would hand every reader of its filesystem a way into the
whole `/ingest` tree. So `/shots*` is a separate route with its own shared
token:

- **write** (`POST /shots`) requires `X-PageTurn-Token`, matching `SHOT_TOKEN`
- **read** (`GET /shots/index.json`, `GET /shots/<name>`) is public, because the
  phone fetches the index through the public host with no Access headers

That is the tradeoff in one line: anyone who can reach the host can list and
download the screenshots; nobody can upload without the token. The route is
only published through the Cloudflare tunnel, never bound publicly on the lab.

## Deploy

`receiver.py` is mounted into a stock `python:3-alpine` container the same way
`cwa-ingest-api` is (`ops/cwa/ingest-api.py`), so there is no image to build.

1. Put the service and its token on the lab next to the compose file:

   ```bash
   scp ops/shots/receiver.py lab:~/docker/calibre-web-automated/shots.py
   ssh lab 'umask 077; printf "SHOT_TOKEN=%s\n" "$(python3 -c "import secrets;print(secrets.token_urlsafe(24))")" \
       > ~/docker/calibre-web-automated/shots.env'
   ```

2. Back up and edit `Caddyfile` / `docker-compose.yml`, then:

   ```bash
   ssh lab 'cd ~/docker/calibre-web-automated && docker compose up -d'
   ```

   Wiring used on the lab (backups: `Caddyfile.bak-20261102-shots`,
   `docker-compose.yml.bak-20261102-shots`):

   ```caddyfile
   # Caddyfile, before `respond "Not found" 404`
   handle /shots {
       reverse_proxy cwa-shots-api:8082
   }
   handle_path /shots/* {
       reverse_proxy cwa-shots-api:8082
   }
   ```

   ```yaml
   # docker-compose.yml
   cwa-shots-api:
     image: python:3-alpine
     container_name: cwa-shots-api
     restart: unless-stopped
     command: python /app/receiver.py
     volumes:
       - ./shots:/shots
       - ./shots.py:/app/receiver.py:ro
     environment:
       - SHOT_DIR=/shots
       - SHOTS_MAX_MB=20
     env_file:
       - ./shots.env
   ```

   The exact-path `handle` exists because `handle_path /shots/*` does not match
   a POST to `/shots` without the trailing slash. The service accepts both
   `/shots/...` and the stripped form, so either route works.

3. Read the token and store it on the Kindle. It belongs in
   `G_reader_settings` next to the other PageTurn keys, in
   `settings.reader.lua`:

   ```lua
   ["pageturn_share_token"] = "<token>",
   ["pageturn_share_url"] = "https://books.example.dev",
   ```

   or use the plugin's own menu (PageTurn -> Screenshot upload).

`SHOT_DIR` is `/shots` inside the container, bind-mounted to
`~/docker/calibre-web-automated/shots` on the lab.

## Verify

```bash
curl -sS -o /dev/null -w '%{http_code}\n' \
     -X POST https://books.example.dev/shots/ -H 'Content-Type: image/png' \
     -H 'X-Filename: x.png' --data-binary @x.png          # 401, no token

curl -sS -X POST https://books.example.dev/shots/ -H 'Content-Type: image/png' \
     -H 'X-Filename: x.png' -H "X-PageTurn-Token: $TOKEN" --data-binary @x.png
curl -sS https://books.example.dev/shots/index.json
curl -sS -o copy.png https://books.example.dev/shots/x.png
```
