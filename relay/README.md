# WhisperLine Stateless UDP Relay

Lightweight, zero-dependency Python 3 UDP relay for WhisperLine. It forwards opaque encrypted packets between two peers behind symmetric NATs without logging payloads/keys or writing anything to disk.

## Protocol Summary

- **Register (`WLRG`)**: `b"WLRG"` (4B) + `room_token` (16B) + `sender_slot` (4B) -> registers/refreshes the sender's `(ip, port)` (max 2 slots per room) and replies `b"WLOK"`.
- **Forward (`WLFW`)**: `b"WLFW"` (4B) + `room_token` (16B) + `sender_slot` (4B) + `payload` (N bytes) -> updates sender's address and forwards `payload` verbatim to the other active slot in the room (seen within the last 90 seconds).

---

## Deploying on Google Cloud Always Free (`e2-micro`)

Google Cloud's **Always Free** tier includes one `e2-micro` VM per month in eligible US regions.

### 1. Create the `e2-micro` VM

1. Open the [Google Cloud Console](https://console.cloud.google.com/) -> **Compute Engine** -> **VM instances** -> **Create instance**.
2. **Region**: Choose one of the Always Free-eligible regions:
   - `us-central1` (Iowa)
   - `us-west1` (Oregon)
   - `us-east1` (South Carolina)
3. **Machine type**: `e2-micro` (2 vCPU, 1 GB memory).
4. **Boot disk**:
   - **OS**: Ubuntu **24.04 LTS** (x86/64)
   - **Boot disk type**: **Standard persistent disk** (`pd-standard`)
   - **Size**: **30 GB** (Always Free limit)
5. **Networking**:
   - Ensure **External IPv4 address** is set to **Ephemeral** (Always Free includes ephemeral external IPs; note the assigned IP after creation, or update it if the VM is stopped/restarted).
   - Add a network tag, e.g. `whisperline-relay`.
6. Click **Create**.

### 2. Add a VPC Firewall Rule for UDP `51820`

1. Go to **VPC network** -> **Firewall** -> **Create firewall rule**.
2. Configure the rule:
   - **Name**: `allow-whisperline-udp-51820`
   - **Direction of traffic**: `Ingress`
   - **Action on match**: `Allow`
   - **Targets**: `Specified target tags` -> `whisperline-relay` (or `All instances in the network`)
   - **Source IPv4 ranges**: `0.0.0.0/0`
   - **Protocols and ports**: Select **Specified protocols and ports**, check **UDP**, and enter `51820`.
3. Click **Create**.

### 3. Copy `whisperline_relay.py` and Run via `systemd`

SSH into your VM (via the Cloud Console **SSH** button or `gcloud compute ssh`), then install the script and configure `systemd`:

```bash
# 1. Create a dedicated directory and copy whisperline_relay.py
sudo mkdir -p /opt/whisperline-relay
sudo cp whisperline_relay.py /opt/whisperline-relay/whisperline_relay.py
sudo chmod 755 /opt/whisperline-relay/whisperline_relay.py
```

Create `/etc/systemd/system/whisperline-relay.service`:

```bash
sudo tee /etc/systemd/system/whisperline-relay.service > /dev/null <<'EOF'
[Unit]
Description=WhisperLine Stateless UDP Relay
After=network-online.target
Wants=network-online.target

[Service]
Type=simple
User=nobody
Group=nogroup
ExecStart=/usr/bin/python3 /opt/whisperline-relay/whisperline_relay.py --port 51820
Restart=always
RestartSec=3
NoNewPrivileges=true
PrivateTmp=true
ProtectSystem=strict
ProtectHome=true

[Install]
WantedBy=multi-user.target
EOF
```

Enable and start the service so it runs immediately and auto-starts on reboot:

```bash
sudo systemctl daemon-reload
sudo systemctl enable --now whisperline-relay.service
sudo systemctl status whisperline-relay.service
```

### 4. Configure WhisperLine on Both Phones

1. Copy the VM's external IPv4 address from **Compute Engine -> VM instances**.
2. Open **WhisperLine** on both phones and enter `<VM_EXTERNAL_IP>:51820` in the **Relay Fallback** field.

---

## Free No-Credit-Card Option (Render.com WebSocket Relay)

If you don't want to enter a credit card for Google Cloud, you can deploy the stateless Node.js WebSocket (`wss://`) relay (`ws_relay.js`) on [Render.com](https://render.com/) using their **Free Web Service** tier (no credit card required).

### 1. Deploy `relay/` to Render

1. Push this repository (or just the `relay/` folder) to GitHub/GitLab.
2. Sign in to [Render](https://dashboard.render.com/) -> **New +** -> **Web Service** and connect your repository.
3. Configure the service:
   - **Root Directory**: `relay`
   - **Runtime**: `Node`
   - **Build Command**: `npm install`
   - **Start Command**: `node ws_relay.js`
   - **Instance Type**: **Free**
4. Click **Create Web Service**. Render will automatically assign a TLS-enabled URL like `https://<your-service>.onrender.com`.

### 2. Configure WhisperLine on Both Phones

1. Open **WhisperLine** on both phones.
2. Expand **Relay Fallback (Optional)** and paste `wss://<your-service>.onrender.com` (or `https://<your-service>.onrender.com`, which WhisperLine normalizes to `wss://`).
3. Tap **Save**. WhisperLine will connect over TLS WebSocket (`WLRG` -> `WLOK`) and only route encrypted packets through the relay if direct P2P hole-punching fails.
   - *Note*: Render Free services spin down after 15 minutes of inactivity and take ~30–50 seconds to wake on the first connection.
