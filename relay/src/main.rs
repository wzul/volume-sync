//! Volume Sync relay (WebSocket)
//!
//! Satu proses kecil yang menyiarkan perubahan volume dalam "bilik".
//! Direka untuk RAM rendah:
//!   * 2 worker thread sahaja (`worker_threads = 2`)
//!   * setiap klien ada antrian terhad (64 mesej) — klien lambat digugurkan
//!   * mesej maksimum 16 KiB, sambungan idle ditutup selepas 90s
//!   * tiada buffering sejarah / tiada storage
//!
//! Protokol (JSON per frame teks):
//!   C->S  {"type":"join","room":"AB12","name":"Pixel 7"}
//!   C->S  {"type":"volume","pct":40}
//!   C->S  {"type":"ping"}
//!   S->C  {"type":"joined","room":"AB12","peers":2,"name":"Pixel 7"}
//!   S->C  {"type":"peers","count":3}
//!   S->C  {"type":"volume","from":"Pixel 7","pct":40}
//!   S->C  {"type":"pong"}
//!   S->C  {"type":"error","message":"..."}
//!
//! `GET /` (bukan WebSocket) memulangkan status JSON ringkas untuk health check.

use futures_util::{SinkExt, StreamExt};
use serde_json::{json, Value};
use std::collections::HashMap;
use std::net::SocketAddr;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex, OnceLock};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};
use tokio::time::Instant as TokioInstant;
use tokio::io::AsyncWriteExt;
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::mpsc;
use tokio::time::{timeout, timeout_at, MissedTickBehavior};
use tokio_tungstenite::accept_async_with_config;
use tokio_tungstenite::tungstenite::protocol::WebSocketConfig;
use tokio_tungstenite::tungstenite::Message;

// ---------- tetapan ----------
const MAX_MSG: usize = 16 * 1024;
const MAX_ROOM_NAME: usize = 16;
const MAX_CLIENTS_PER_ROOM: usize = 32;
const MAX_ROOMS: usize = 5000;
const SEND_QUEUE: usize = 64;
const PING_SECS: u64 = 25;
const READ_IDLE_SECS: u64 = 90;
const HEADER_SNIFF_MAX: usize = 4096;

static NEXT_ID: AtomicU64 = AtomicU64::new(1);
static START: OnceLock<Instant> = OnceLock::new();

fn uptime() -> Duration {
    START.get().map(|s| s.elapsed()).unwrap_or_default()
}

fn log(msg: impl AsRef<str>) {
    let secs = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0)
        % 86_400;
    println!(
        "[{:02}:{:02}:{:02}] {}",
        secs / 3600,
        (secs % 3600) / 60,
        secs % 60,
        msg.as_ref()
    );
}

// ---------- pendaftaran bilik ----------
struct Client {
    tx: mpsc::Sender<String>,
}

#[derive(Default)]
struct Rooms {
    rooms: HashMap<String, HashMap<u64, Client>>,
    of_client: HashMap<u64, String>,
}

#[derive(Clone)]
struct Hub {
    inner: Arc<Mutex<Rooms>>,
}

impl Hub {
    fn new() -> Self {
        Self {
            inner: Arc::new(Mutex::new(Rooms::default())),
        }
    }

    fn stats(&self) -> (usize, usize) {
        let g = self.inner.lock().unwrap();
        (g.rooms.len(), g.of_client.len())
    }

    fn peer_count(&self, room: &str) -> usize {
        let g = self.inner.lock().unwrap();
        g.rooms.get(room).map_or(0, |m| m.len())
    }

    fn join(
        &self,
        id: u64,
        room: &str,
        tx: mpsc::Sender<String>,
    ) -> Result<(Option<String>, usize), &'static str> {
        let mut g = self.inner.lock().unwrap();

        if g.of_client.get(&id).map(|r| r == room).unwrap_or(false) {
            return Ok((None, g.rooms.get(room).map_or(0, |m| m.len())));
        }
        let exists = g.rooms.contains_key(room);
        if !exists && g.rooms.len() >= MAX_ROOMS {
            return Err("Pelayan penuh, cuba lagi nanti");
        }
        if g.rooms.get(room).map_or(0, |m| m.len()) >= MAX_CLIENTS_PER_ROOM {
            return Err("Bilik sudah penuh (maks 32 peranti)");
        }

        let old = g.of_client.remove(&id);
        if let Some(old_room) = &old {
            let now_empty = match g.rooms.get_mut(old_room) {
                Some(map) => {
                    map.remove(&id);
                    map.is_empty()
                }
                None => false,
            };
            if now_empty {
                g.rooms.remove(old_room);
            }
        }

        let map = g.rooms.entry(room.to_string()).or_default();
        map.insert(id, Client { tx });
        let count = map.len();
        g.of_client.insert(id, room.to_string());
        Ok((old, count))
    }

    fn leave(&self, id: u64) -> Option<(String, usize)> {
        let mut g = self.inner.lock().unwrap();
        let room = g.of_client.remove(&id)?;
        let left = match g.rooms.get_mut(&room) {
            Some(map) => {
                map.remove(&id);
                map.len()
            }
            None => 0,
        };
        if left == 0 {
            g.rooms.remove(&room);
        }
        Some((room, left))
    }

    /// Hantar payload ke semua klien bilik kecuali `except`.
    fn broadcast(&self, room: &str, payload: &str, except: Option<u64>) {
        let mut g = self.inner.lock().unwrap();
        let mut dead: Vec<u64> = Vec::new();
        let mut empty = false;
        if let Some(map) = g.rooms.get_mut(room) {
            for (id, client) in map.iter() {
                if Some(*id) == except {
                    continue;
                }
                if client.tx.try_send(payload.to_string()).is_err() {
                    dead.push(*id);
                }
            }
            for id in &dead {
                map.remove(id);
            }
            empty = map.is_empty();
        }
        for id in &dead {
            g.of_client.remove(id);
        }
        if empty {
            g.rooms.remove(room);
        }
        if !dead.is_empty() {
            log(format!(
                "{} klien lambat digugurkan dari bilik {room}",
                dead.len()
            ));
        }
    }
}

fn normalize_room(raw: &str) -> Option<String> {
    let room: String = raw.trim().to_uppercase();
    if room.is_empty()
        || room.len() > MAX_ROOM_NAME
        || !room.chars().all(|c| c.is_ascii_alphanumeric())
    {
        return None;
    }
    Some(room)
}

fn reply(tx: &mpsc::Sender<String>, value: Value) {
    let _ = tx.try_send(value.to_string());
}

// ---------- handshake ----------
/// Baca (tanpa consume) permulaan permintaan HTTP supaya kita boleh bezakan
/// WebSocket upgrade daripada health-check biasa.
async fn sniff(stream: &TcpStream) -> std::io::Result<Vec<u8>> {
    let mut head = Vec::with_capacity(1024);
    let deadline = TokioInstant::now() + Duration::from_secs(10);
    loop {
        let mut tmp = [0u8; 1024];
        let n = match timeout_at(deadline, stream.peek(&mut tmp)).await {
            Err(_) => return Ok(head),
            Ok(res) => res?,
        };
        if n == 0 {
            return Ok(head);
        }
        head.extend_from_slice(&tmp[..n]);
        if head.windows(4).any(|w| w == b"\r\n\r\n") || head.len() >= HEADER_SNIFF_MAX {
            return Ok(head);
        }
        tokio::time::sleep(Duration::from_millis(5)).await;
    }
}

async fn handle(stream: TcpStream, addr: SocketAddr, hub: Hub) {
    let _ = stream.set_nodelay(true);

    let head = match timeout(Duration::from_secs(10), sniff(&stream)).await {
        Ok(Ok(h)) => h,
        _ => return,
    };
    let lower = String::from_utf8_lossy(&head).to_ascii_lowercase();
    let wants_ws = lower.starts_with("get ") && lower.contains("upgrade:");

    if !wants_ws {
        let (rooms, clients) = hub.stats();
        let body = json!({
            "service": "volume-sync-relay",
            "version": env!("CARGO_PKG_VERSION"),
            "uptime_secs": uptime().as_secs(),
            "rooms": rooms,
            "clients": clients,
            "websocket": "ws://<host>/"
        })
        .to_string();
        let response = format!(
            "HTTP/1.1 200 OK\r\ncontent-type: application/json\r\ncontent-length: {}\r\nconnection: close\r\n\r\n{}",
            body.len(),
            body
        );
        let mut stream = stream;
        let _ = stream.write_all(response.as_bytes()).await;
        let _ = stream.shutdown().await;
        return;
    }

    if let Err(err) = client_loop(stream, addr, hub).await {
        log(format!("! {addr}: {err}"));
    }
}

async fn client_loop(stream: TcpStream, addr: SocketAddr, hub: Hub) -> Result<(), String> {
    let mut config = WebSocketConfig::default();
    config.max_message_size = Some(MAX_MSG);
    config.max_frame_size = Some(MAX_MSG);

    let ws = accept_async_with_config(stream, Some(config))
        .await
        .map_err(|e| e.to_string())?;

    let (mut sink, mut source) = ws.split();
    let id = NEXT_ID.fetch_add(1, Ordering::Relaxed);
    let (tx, mut rx) = mpsc::channel::<String>(SEND_QUEUE);

    // Satu task penulis: mesej keluar + ping berkala (ping juga menyekat
    // sambungan idle melalui Cloudflare Tunnel).
    let writer = tokio::spawn(async move {
        let mut ping = tokio::time::interval(Duration::from_secs(PING_SECS));
        ping.set_missed_tick_behavior(MissedTickBehavior::Delay);
        ping.tick().await; // buang tick pertama
        loop {
            tokio::select! {
                out = rx.recv() => match out {
                    Some(text) => {
                        if sink.send(Message::Text(text)).await.is_err() { break; }
                    }
                    None => break,
                },
                _ = ping.tick() => {
                    if sink.send(Message::Ping(Vec::new())).await.is_err() { break; }
                }
            }
        }
        let _ = sink.close().await;
    });

    let mut name = format!("peranti-{id}");
    let mut room: Option<String> = None;
    let started = Instant::now();

    loop {
        let next = timeout(Duration::from_secs(READ_IDLE_SECS), source.next()).await;
        let message = match next {
            Err(_) => {
                log(format!("{addr}: idle > {READ_IDLE_SECS}s, tutup"));
                break;
            }
            Ok(None) | Ok(Some(Err(_))) => break,
            Ok(Some(Ok(m))) => m,
        };

        match message {
            Message::Text(text) => {
                if text.len() > MAX_MSG {
                    break;
                }
                let value: Value = match serde_json::from_str(&text) {
                    Ok(v) => v,
                    Err(_) => {
                        reply(&tx, json!({"type":"error","message":"JSON tidak sah"}));
                        continue;
                    }
                };
                let kind = value.get("type").and_then(|v| v.as_str()).unwrap_or("");

                match kind {
                    "join" => {
                        let raw_room = value.get("room").and_then(|v| v.as_str()).unwrap_or("");
                        let raw_name = value.get("name").and_then(|v| v.as_str()).unwrap_or("");
                        if !raw_name.trim().is_empty() {
                            name = raw_name.trim().chars().take(40).collect();
                        }
                        let Some(room_name) = normalize_room(raw_room) else {
                            reply(
                                &tx,
                                json!({"type":"error","message":"Kod bilik tidak sah (A-Z, 0-9, maks 16)"}),
                            );
                            continue;
                        };
                        match hub.join(id, &room_name, tx.clone()) {
                            Err(msg) => reply(&tx, json!({"type":"error","message":msg})),
                            Ok((old_room, count)) => {
                                if let Some(old) = old_room {
                                    let n = hub.peer_count(&old);
                                    hub.broadcast(
                                        &old,
                                        &json!({"type":"peers","count":n}).to_string(),
                                        Some(id),
                                    );
                                }
                                room = Some(room_name.clone());
                                reply(
                                    &tx,
                                    json!({"type":"joined","room":room_name,"peers":count,"name":name}),
                                );
                                hub.broadcast(
                                    &room_name,
                                    &json!({"type":"peers","count":count}).to_string(),
                                    Some(id),
                                );
                                log(format!("{addr} {name} sertai bilik {room_name} ({count} peranti)"));
                            }
                        }
                    }
                    "volume" => {
                        let Some(current_room) = room.as_ref() else {
                            reply(&tx, json!({"type":"error","message":"Sertai bilik dahulu"}));
                            continue;
                        };
                        let pct = value.get("pct").and_then(|v| v.as_f64());
                        let pct = match pct {
                            Some(p) if (0.0..=100.0).contains(&p) => p.round() as i64,
                            _ => {
                                reply(
                                    &tx,
                                    json!({"type":"error","message":"Nilai volume tidak sah"}),
                                );
                                continue;
                            }
                        };
                        hub.broadcast(
                            current_room,
                            &json!({"type":"volume","from":name,"pct":pct}).to_string(),
                            Some(id),
                        );
                    }
                    "ping" => reply(&tx, json!({"type":"pong"})),
                    "" => reply(&tx, json!({"type":"error","message":"Tiada medan type"})),
                    other => reply(
                        &tx,
                        json!({"type":"error","message":format!("Jenis tidak dikenali: {other}")}),
                    ),
                }
            }
            Message::Close(_) => break,
            Message::Ping(_) | Message::Pong(_) | Message::Binary(_) | Message::Frame(_) => {}
        }
    }

    if let Some((room_name, count)) = hub.leave(id) {
        hub.broadcast(
            &room_name,
            &json!({"type":"peers","count":count}).to_string(),
            None,
        );
    }
    writer.abort();
    log(format!(
        "{addr} {name} putus selepas {}s",
        started.elapsed().as_secs()
    ));
    Ok(())
}

#[tokio::main(worker_threads = 2)]
async fn main() {
    START.set(Instant::now()).ok();

    let port: u16 = std::env::var("PORT")
        .ok()
        .and_then(|p| p.parse().ok())
        .unwrap_or(8765);
    let bind = std::env::var("BIND").unwrap_or_else(|_| "0.0.0.0".to_string());
    let hub = Hub::new();

    let listener = match TcpListener::bind((bind.as_str(), port)).await {
        Ok(l) => l,
        Err(e) => {
            eprintln!("Gagal bind {bind}:{port} — {e}");
            std::process::exit(1);
        }
    };

    log(format!(
        "volume-sync-relay v{} mendengar ws://{bind}:{port}/ (Rust, 2 worker)",
        env!("CARGO_PKG_VERSION")
    ));

    loop {
        tokio::select! {
            accepted = listener.accept() => match accepted {
                Ok((stream, addr)) => {
                    let hub = hub.clone();
                    tokio::spawn(async move { handle(stream, addr, hub).await });
                }
                Err(e) => log(format!("! accept: {e}")),
            },
            _ = tokio::signal::ctrl_c() => {
                log("Menutup relay…");
                break;
            }
        }
    }
}
