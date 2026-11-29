use jni::{
    JNIEnv,
    objects::{JClass, JString},
    sys::{jlong, jstring},
};
use serde_json::{Value, json};
use soulseek_rs::{CancelHandle, Client, ClientSettings, DownloadStatus, PeerAddress, SoulseekRs};
use std::{
    collections::HashMap,
    fs,
    path::{Path, PathBuf},
    sync::{
        Arc, Mutex, OnceLock,
        atomic::{AtomicBool, AtomicI64, Ordering},
    },
    time::{Duration, Instant},
};

#[cfg(test)]
mod fixture_tests;

type Result<T> = std::result::Result<T, &'static str>;
const MAX_RESULTS: usize = 2000;
// shortcut: 128 MiB per probe session in app cache, use a persistent disk budget for production.
const MAX_FILE_BYTES: u64 = 128 * 1024 * 1024;

struct Session {
    client: Mutex<Client>,
    cancel: CancelHandle,
    stop_search: Arc<AtomicBool>,
    root: PathBuf,
}

static SESSIONS: OnceLock<Mutex<HashMap<i64, Arc<Session>>>> = OnceLock::new();
static NEXT_ID: AtomicI64 = AtomicI64::new(1);

fn registry() -> &'static Mutex<HashMap<i64, Arc<Session>>> {
    SESSIONS.get_or_init(|| Mutex::new(HashMap::new()))
}

fn session(id: i64) -> Result<Arc<Session>> {
    registry()
        .lock()
        .map_err(|_| "Session unavailable")?
        .get(&id)
        .cloned()
        .ok_or("Session is closed")
}

fn text<'a>(value: &'a Value, key: &str, limit: usize) -> Result<&'a str> {
    value
        .get(key)
        .and_then(Value::as_str)
        .filter(|s| !s.is_empty() && s.len() <= limit && !s.chars().any(char::is_control))
        .ok_or("Missing or invalid text")
}

fn receive_only_settings(
    username: &str,
    password: &str,
    host: &str,
    port: u16,
) -> Result<ClientSettings> {
    if username.is_empty()
        || username.len() > 100
        || password.is_empty()
        || password.len() > 256
        || host.is_empty()
        || host.len() > 253
        || port == 0
        || [username, password, host]
            .iter()
            .any(|s| s.chars().any(char::is_control))
    {
        return Err("Enter a valid account and server address");
    }
    Ok(ClientSettings {
        server_address: PeerAddress::new(host.to_owned(), port),
        listen_port: 0,
        shared_directories: Vec::new(),
        accept_children: false,
        ..ClientSettings::new(username, password)
    })
}

fn validate_remote_path(path: &str) -> Result<&str> {
    if path.is_empty()
        || path.len() > 2048
        || path.chars().any(char::is_control)
        || path
            .split(['/', '\\'])
            .any(|part| part == "." || part == "..")
    {
        return Err("Unsupported peer filename");
    }
    // The full path is the peer's wire identifier. Only its basename is joined locally.
    path.rsplit(['/', '\\'])
        .next()
        .filter(|s| {
            !s.is_empty()
                && s.len() <= 240
                && !s.contains(':')
                && !matches!(*s, ".identity" | ".identity.tmp")
        })
        .ok_or("Unsupported peer filename")
}

fn create(root: &Path, config: &Value) -> Result<i64> {
    let port = config.get("port").and_then(Value::as_u64).unwrap_or(2416);
    let settings = receive_only_settings(
        text(config, "username", 100)?,
        text(config, "password", 256)?,
        config
            .get("host")
            .and_then(Value::as_str)
            .unwrap_or("server.slsknet.org"),
        u16::try_from(port).map_err(|_| "Invalid server port")?,
    )?;
    fs::create_dir_all(root).map_err(|_| "Cannot open private staging")?;
    let root = root
        .canonicalize()
        .map_err(|_| "Cannot open private staging")?;
    let client = Client::with_settings(settings);
    client.set_max_peers(32);
    let entry = Arc::new(Session {
        cancel: client.cancel_handle(),
        client: Mutex::new(client),
        root,
        stop_search: Arc::new(AtomicBool::new(false)),
    });
    let mut entries = registry().lock().map_err(|_| "Session unavailable")?;
    if entries.len() >= 2 {
        return Err("Close the previous session first");
    }
    let id = NEXT_ID.fetch_add(1, Ordering::Relaxed);
    if id <= 0 {
        return Err("Session limit reached");
    }
    entries.insert(id, entry);
    Ok(id)
}

fn close(id: i64) -> Result<()> {
    let removed = registry()
        .lock()
        .map_err(|_| "Session unavailable")?
        .remove(&id);
    if let Some(entry) = removed {
        entry.stop_search.store(true, Ordering::Relaxed);
        entry.cancel.cancel();
        let mut client = entry.client.lock().map_err(|_| "Session unavailable")?;
        for download in client.get_all_downloads() {
            let _ = client.cancel_download(&download.username, &download.filename);
        }
        client.disconnect();
    }
    Ok(())
}

fn stage_directory(root: &Path, id: &str, identity: &Value) -> Result<PathBuf> {
    if id.len() > 64
        || id.is_empty()
        || !id
            .bytes()
            .all(|c| c.is_ascii_alphanumeric() || c == b'-' || c == b'_')
    {
        return Err("Invalid staging identity");
    }
    let directory = root.join(id);
    if fs::symlink_metadata(&directory).is_ok_and(|m| m.file_type().is_symlink()) {
        return Err("Invalid staging directory");
    }
    fs::create_dir_all(&directory).map_err(|_| "Cannot create staging directory")?;
    let directory = directory
        .canonicalize()
        .map_err(|_| "Cannot open staging directory")?;
    if directory.parent() != Some(root) {
        return Err("Staging escaped private storage");
    }
    let receipt = directory.join(".identity");
    let bytes = identity.to_string();
    if receipt.exists() {
        let saved = fs::read(&receipt).map_err(|_| "Cannot read staging identity")?;
        if saved != bytes.as_bytes() {
            return Err("Source changed; create a new transfer");
        }
    } else {
        use std::io::Write;
        let mut file = fs::OpenOptions::new()
            .write(true)
            .create(true)
            .truncate(true)
            .open(directory.join(".identity.tmp"))
            .map_err(|_| "Cannot save staging identity")?;
        file.write_all(bytes.as_bytes())
            .map_err(|_| "Cannot save staging identity")?;
        file.sync_all()
            .map_err(|_| "Cannot save staging identity")?;
        fs::rename(directory.join(".identity.tmp"), receipt)
            .map_err(|_| "Cannot commit staging identity")?;
    }
    Ok(directory)
}

fn call(id: i64, request: &Value) -> Result<Value> {
    let entry = session(id)?;
    let operation = text(request, "op", 24)?;
    if operation == "cancel" {
        entry.stop_search.store(true, Ordering::Relaxed);
        entry.cancel.cancel();
        return Ok(json!({"cancelled":true}));
    }
    let mut client = entry.client.lock().map_err(|_| "Session unavailable")?;
    if entry.cancel.is_cancelled() {
        return Err("Session cancelled; connect again");
    }
    match operation {
        "login" => {
            client
                .connect()
                .map_err(|_| "Could not connect to Soulseek")?;
            match client.login() {
                Ok(true) => {}
                Ok(false) | Err(SoulseekRs::AuthenticationFailed) => {
                    return Err("Soulseek rejected the login");
                }
                Err(_) => return Err("Soulseek login failed or timed out"),
            }
            Ok(
                json!({"port":client.listen_port(), "sharedFiles":client.shared_counts().1,
                "sharedFolders":client.shared_counts().0}),
            )
        }
        "search" => {
            let before = soulseek_rs::message::search_probe::counts();
            let query = text(request, "query", 180)?;
            let milliseconds = request
                .get("timeoutMs")
                .and_then(Value::as_u64)
                .unwrap_or(6000)
                .clamp(100, 15000);
            let results = client
                .search_with_cancel(
                    query,
                    Duration::from_millis(milliseconds),
                    Some(entry.stop_search.clone()),
                )
                .map_err(|_| "Soulseek search failed")?;
            let _ = client.forget_search(query);
            if entry.cancel.is_cancelled() {
                return Err("Search cancelled");
            }
            if client.session_loss().is_some() {
                return Err("The Soulseek server disconnected. Reopen Soulseek and connect again.");
            }
            let after = soulseek_rs::message::search_probe::counts();
            let matching_replies = results.len();
            let advertised_files: usize = results.iter().map(|result| result.files.len()).sum();
            let mut invalid_paths = 0;
            let mut invalid_sizes = 0;
            let mut files = Vec::new();
            let mut truncated = false;
            for result in results {
                for file in result.files {
                    if validate_remote_path(&file.name).is_err() {
                        invalid_paths += 1;
                        continue;
                    }
                    if file.size == 0 || file.size > MAX_FILE_BYTES {
                        invalid_sizes += 1;
                        continue;
                    }
                    if files.len() == MAX_RESULTS {
                        truncated = true;
                        break;
                    }
                    files.push(
                        json!({"peer":result.username, "path":file.name, "size":file.size,
                        "bitrate":file.attribs.get(&0), "durationSeconds":file.attribs.get(&1),
                        "sampleRate":file.attribs.get(&4), "bits":file.attribs.get(&5),
                        "slots":result.slots, "speed":result.speed}),
                    );
                }
            }
            Ok(json!({
                "files": files,
                "truncated": truncated,
                "brokeredConnections": after[0].wrapping_sub(before[0]),
                "receivedReplies": after[1].wrapping_sub(before[1]),
                "rejectedReplies": after[2].wrapping_sub(before[2]),
                "matchingReplies": matching_replies,
                "advertisedFiles": advertised_files,
                "invalidPaths": invalid_paths,
                "invalidSizes": invalid_sizes,
            }))
        }
        "browse" => {
            let peer = text(request, "peer", 100)?;
            let folder = request
                .get("folder")
                .map(|_| text(request, "folder", 2048))
                .transpose()?;
            client
                .browse_user(peer)
                .map_err(|_| "Could not browse peer")?;
            let deadline = Instant::now() + Duration::from_secs(15);
            while Instant::now() < deadline {
                if entry.cancel.is_cancelled() {
                    return Err("Browse cancelled");
                }
                if let Some(directories) = client.take_browse_result(peer) {
                    let mut files = Vec::new();
                    let mut truncated = false;
                    'directories: for directory in directories {
                        if folder.is_some_and(|wanted| directory.name.replace('\\', "/") != wanted) {
                            continue;
                        }
                        for file in directory.files {
                            let path = format!("{}\\{}", directory.name, file.name);
                            if validate_remote_path(&path).is_err()
                                || file.size == 0
                                || file.size > MAX_FILE_BYTES
                            {
                                continue;
                            }
                            if files.len() == MAX_RESULTS {
                                truncated = true;
                                break 'directories;
                            }
                            files.push(json!({"peer":peer,"path":path,"size":file.size,
                                "bitrate":file.attribute(0),"sampleRate":file.attribute(4),"bits":file.attribute(5)}));
                        }
                    }
                    return Ok(json!({"files":files,"truncated":truncated}));
                }
                std::thread::sleep(Duration::from_millis(50));
            }
            Err("Peer did not answer the browse request")
        }
        "receive" => {
            let peer = text(request, "peer", 100)?;
            let path = text(request, "path", 2048)?;
            let basename = validate_remote_path(path)?;
            let size = request
                .get("size")
                .and_then(Value::as_u64)
                .filter(|n| *n > 0 && *n <= MAX_FILE_BYTES)
                .ok_or("Invalid or oversized file")?;
            let downloads = client.get_all_downloads();
            if downloads
                .iter()
                .any(|item| item.username == peer && item.filename == path)
            {
                return Err("File already requested in this test session");
            }
            if downloads.len() >= 32
                || downloads.iter().map(|item| item.size).sum::<u64>() + size > MAX_FILE_BYTES
            {
                return Err("Probe transfer limit reached");
            }
            let identity = json!({"peer":peer,"path":path,"size":size});
            let directory = stage_directory(&entry.root, text(request, "id", 64)?, &identity)?;
            if fs::symlink_metadata(directory.join(basename))
                .is_ok_and(|m| m.file_type().is_symlink())
            {
                return Err("Invalid staged file");
            }
            let completed = directory.join(basename);
            if completed.metadata().is_ok_and(|m| m.is_file() && m.len() == size) {
                return Ok(json!({"queued":false,"file":completed.to_string_lossy()}));
            }
            let (_, receiver) = client
                .download(
                    path.to_owned(),
                    peer.to_owned(),
                    size,
                    directory.to_string_lossy().into_owned(),
                )
                .map_err(|_| "Could not queue peer transfer")?;
            drop(receiver);
            Ok(json!({"queued":true,"file":directory.join(basename).to_string_lossy()}))
        }
        "pause" | "resume" => {
            let peer = text(request, "peer", 100)?;
            let path = text(request, "path", 2048)?;
            let changed = if operation == "pause" {
                client.pause_download(peer, path)
            } else {
                client.resume_download(peer, path)
            };
            Ok(json!({"changed":changed}))
        }
        "discard" => {
            let peer = text(request, "peer", 100)?;
            let path = text(request, "path", 2048)?;
            let _ = client.cancel_download(peer, path);
            Ok(json!({"removed":client.remove_download(peer, path)}))
        }
        "release" => {
            let peer = text(request, "peer", 100)?;
            let path = text(request, "path", 2048)?;
            Ok(json!({"removed":client.remove_download(peer, path)}))
        }
        "status" => {
            let transfers:Vec<_> = client.get_all_downloads().into_iter().take(32).map(|item| {
                let state = match item.status {
                    DownloadStatus::Queued => "Waiting for peer", DownloadStatus::InProgress{..} => "Receiving",
                    DownloadStatus::Paused{..} => "Paused", DownloadStatus::Completed => "Received (not imported)",
                    DownloadStatus::Cancelled => "Cancelled", DownloadStatus::Failed(_) => "Failed", DownloadStatus::TimedOut => "Timed out",
                };
                json!({"peer":item.username,"path":item.filename,"state":state,"bytes":item.bytes_downloaded(),
                    "size":item.size,"queuePosition":item.queue_position,
                    "completed":matches!(item.status, DownloadStatus::Completed),"terminal":item.status.is_terminal()})
            }).collect();
            Ok(
                json!({"transfers":transfers,"sharedFiles":client.shared_counts().1,"uploads":client.uploads().len()}),
            )
        }
        _ => Err("Unknown engine operation"),
    }
}

fn guarded<T>(action: impl FnOnce() -> Result<T>) -> Result<T> {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(action))
        .unwrap_or(Err("Native engine failed"))
}

fn java_text(env: &mut JNIEnv, input: &JString, limit: usize) -> Result<String> {
    let length = env
        .call_method(input, "length", "()I", &[])
        .and_then(|v| v.i())
        .map_err(|_| "Invalid Java text")?;
    if length < 0 || length as usize > limit {
        return Err("Input too large");
    }
    env.get_string(input)
        .map(|s| s.into())
        .map_err(|_| "Invalid Java text")
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_evanna_player_soulseek_NativeSoulseek_nativeCreate(
    mut env: JNIEnv,
    _class: JClass,
    root: JString,
    config: JString,
) -> jlong {
    match guarded(|| {
        let root = java_text(&mut env, &root, 8192)?;
        let config = java_text(&mut env, &config, 4096)?;
        let value: Value =
            serde_json::from_str(&config).map_err(|_| "Invalid account configuration")?;
        create(Path::new(&root), &value)
    }) {
        Ok(id) => id,
        Err(reason) => {
            let _ = env.throw_new("java/io/IOException", reason);
            0
        }
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_evanna_player_soulseek_NativeSoulseek_nativeCall(
    mut env: JNIEnv,
    _class: JClass,
    id: jlong,
    request: JString,
) -> jstring {
    let result = guarded(|| {
        let request = java_text(&mut env, &request, 8192)?;
        let value: Value = serde_json::from_str(&request).map_err(|_| "Invalid engine request")?;
        call(id, &value)
    });
    let result = match result {
        Ok(value) => value,
        Err(error) => json!({"error":error}),
    };
    env.new_string(result.to_string())
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_evanna_player_soulseek_NativeSoulseek_nativeClose(
    _env: JNIEnv,
    _class: JClass,
    id: jlong,
) {
    let _ = guarded(|| close(id));
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn peer_paths_cannot_escape_the_owned_stage() {
        for path in [
            "../song.flac",
            "Album\\..\\song.flac",
            "C:song.flac",
            "Album\\name:stream.flac",
            "C:\\..\\song.flac",
            "Album\\",
            "Album\nSong.flac",
            "Album\\.identity",
        ] {
            assert!(validate_remote_path(path).is_err(), "accepted {path:?}");
        }
        assert_eq!(
            validate_remote_path("Album\\01 - Song.flac").unwrap(),
            "01 - Song.flac"
        );
    }

    #[test]
    fn accepts_remote_roots_but_saves_only_the_basename() {
        for path in [
            "/Music/01 Ghosts I.flac",
            "C:\\Music\\01 Ghosts I.flac",
            "\\\\Library\\Music\\01 Ghosts I.flac",
        ] {
            assert_eq!(
                validate_remote_path(path).unwrap(),
                "01 Ghosts I.flac"
            );
        }
    }

    #[test]
    fn settings_expose_no_local_music() {
        let settings =
            receive_only_settings("fixture", "test password", "127.0.0.1", 2416).unwrap();
        assert!(settings.shared_directories.is_empty());
        assert!(!settings.accept_children);
        assert_eq!(settings.listen_port, 0);
        assert!(receive_only_settings("", "password", "localhost", 2416).is_err());
        assert!(receive_only_settings("fixture", "", "localhost", 2416).is_err());
    }

    #[test]
    fn invalid_or_closed_handles_are_errors() {
        assert!(session(0).is_err());
        assert!(session(-1).is_err());
        assert!(session(i64::MAX).is_err());
    }

    #[test]
    fn phone_peer_responses_have_bounded_inflation() {
        assert!(soulseek_rs::utils::zlib::MAX_INFLATED <= 8 * 1024 * 1024);
        assert!(soulseek_rs::utils::zlib::MAX_INFLATED_LISTING <= 16 * 1024 * 1024);
    }
}
