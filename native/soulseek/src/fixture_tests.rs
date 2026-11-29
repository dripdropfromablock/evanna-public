use super::*;
use soulseek_rs::message::{
    Message,
    peer::{
        FileEntry, SharedDirectory, SharedFileEntry, build_file_search_response,
        build_shared_file_list, parse_shared_file_list,
    },
};
use std::{
    io::{Read, Write},
    net::{TcpListener, TcpStream},
    sync::mpsc,
    thread,
};

fn read_frame(stream: &mut TcpStream) -> std::io::Result<Message> {
    let mut prefix = [0u8; 4];
    stream.read_exact(&mut prefix)?;
    let size = u32::from_le_bytes(prefix) as usize;
    assert!((4..=65536).contains(&size));
    let mut bytes = prefix.to_vec();
    bytes.resize(size + 4, 0);
    stream.read_exact(&mut bytes[4..])?;
    let mut message = Message::new_with_data(bytes);
    message.set_pointer(8);
    Ok(message)
}

fn send(stream: &mut TcpStream, message: Message) {
    stream.write_all(&message.get_buffer()).unwrap();
}

#[test]
fn controlled_login_search_browse_and_empty_shares() {
    let server = TcpListener::bind("127.0.0.1:0").unwrap();
    let server_port = server.local_addr().unwrap().port();
    let (token_tx, token_rx) = mpsc::channel();
    let stopping = Arc::new(AtomicBool::new(false));
    let server_stop = stopping.clone();
    let server_worker = thread::spawn(move || {
        let (mut stream, _) = server.accept().unwrap();
        stream
            .set_read_timeout(Some(Duration::from_millis(500)))
            .unwrap();
        while !server_stop.load(Ordering::Relaxed) {
            let mut message = match read_frame(&mut stream) {
                Ok(message) => message,
                Err(error)
                    if matches!(
                        error.kind(),
                        std::io::ErrorKind::TimedOut | std::io::ErrorKind::WouldBlock
                    ) =>
                {
                    continue;
                }
                Err(_) => break,
            };
            match message.get_message_code() {
                1 => {
                    assert_eq!(message.read_string(), "evanna-fixture");
                    assert_eq!(message.read_string(), "fixture-password");
                    send(
                        &mut stream,
                        Message::new()
                            .write_int32(1)
                            .write_int8(1)
                            .write_string("Controlled test")
                            .clone(),
                    );
                }
                26 => {
                    token_tx.send(message.read_int32()).unwrap();
                }
                _ => {}
            }
        }
    });
    let directory =
        std::env::temp_dir().join(format!("evanna-engine-login-{}", std::process::id()));
    let id = create(
        &directory,
        &json!({"username":"evanna-fixture","password":"fixture-password",
        "host":"127.0.0.1","port":server_port}),
    )
    .unwrap();
    let connected = call(id, &json!({"op":"login"})).unwrap();
    assert_eq!(connected["sharedFiles"], 0);
    let port = connected["port"].as_u64().unwrap();
    let mut peer = TcpStream::connect(format!("127.0.0.1:{port}")).unwrap();
    peer.set_read_timeout(Some(Duration::from_secs(5))).unwrap();
    send(
        &mut peer,
        Message::new()
            .write_int8(1)
            .write_string("fixture-peer")
            .write_string("P")
            .write_int32(0)
            .clone(),
    );
    send(&mut peer, Message::new().write_int32(15).clone());
    assert_eq!(read_frame(&mut peer).unwrap().get_message_code(), 16);
    let peer_worker = thread::spawn(move || {
        let token = token_rx.recv_timeout(Duration::from_secs(5)).unwrap();
        let files = [FileEntry {
            name: "Fixture\\song.flac",
            size: 64,
            attribs: &[(4, 44100), (5, 24)],
        }];
        send(
            &mut peer,
            build_file_search_response("fixture-peer", token, &files, 1, 100000, 0),
        );
        let listing = build_shared_file_list(&[
            SharedDirectory {
                name: "Unrelated".to_owned(),
                files: (0..MAX_RESULTS)
                    .map(|index| SharedFileEntry {
                        name: format!("track-{index}.flac"),
                        size: 64,
                        attributes: vec![],
                    })
                    .collect(),
            },
            SharedDirectory {
                name: "Fixture\\Album".to_owned(),
                files: vec![SharedFileEntry {
                    name: "song.flac".to_owned(),
                    size: 64,
                    attributes: vec![(4, 44100), (5, 24)],
                }],
            },
        ]);
        for _ in 0..2 {
            assert_eq!(read_frame(&mut peer).unwrap().get_message_code(), 4);
            send(&mut peer, listing.clone());
        }
        send(&mut peer, Message::new().write_int32(4).clone());
        let mut listing = read_frame(&mut peer).unwrap();
        assert_eq!(listing.get_message_code(), 5);
        assert!(
            parse_shared_file_list(&mut listing).is_empty(),
            "Receive-only client exposed files"
        );
        let mut queued = read_frame(&mut peer).unwrap();
        assert_eq!(queued.get_message_code(), 43);
        assert_eq!(queued.read_string(), "Fixture\\song.flac");
        let token = 700001u32;
        send(
            &mut peer,
            Message::new()
                .write_int32(40)
                .write_int32(1)
                .write_int32(token + 1)
                .write_string("Fixture\\song.flac")
                .write_int64(65)
                .clone(),
        );
        let mut declined = read_frame(&mut peer).unwrap();
        assert_eq!(declined.get_message_code(), 41);
        assert_eq!(declined.read_int32(), token + 1);
        assert_eq!(declined.read_int8(), 0, "a changed size must be declined");
        send(
            &mut peer,
            Message::new()
                .write_int32(40)
                .write_int32(1)
                .write_int32(token)
                .write_string("Fixture\\song.flac")
                .write_int64(64)
                .clone(),
        );
        let mut accepted = read_frame(&mut peer).unwrap();
        assert_eq!(accepted.get_message_code(), 41);
        assert_eq!(accepted.read_int32(), token);
        assert_eq!(accepted.read_int8(), 1);
        let mut transfer = TcpStream::connect(format!("127.0.0.1:{port}")).unwrap();
        transfer
            .set_read_timeout(Some(Duration::from_secs(5)))
            .unwrap();
        send(
            &mut transfer,
            Message::new()
                .write_int8(1)
                .write_string("fixture-peer")
                .write_string("F")
                .write_int32(token)
                .clone(),
        );
        transfer.write_all(&token.to_le_bytes()).unwrap();
        let mut offset = [0u8; 8];
        transfer.read_exact(&mut offset).unwrap();
        assert_eq!(u64::from_le_bytes(offset), 0);
        transfer.write_all(&(0u8..64).collect::<Vec<_>>()).unwrap();
        transfer.shutdown(std::net::Shutdown::Write).unwrap();
    });
    let search = call(
        id,
        &json!({"op":"search","query":"fixture","timeoutMs":800}),
    )
    .unwrap();
    assert_eq!(search["files"].as_array().unwrap().len(), 1);
    assert_eq!(search["files"][0]["path"], "Fixture\\song.flac");
    let browse = call(id, &json!({"op":"browse","peer":"fixture-peer"})).unwrap();
    assert_eq!(browse["files"].as_array().unwrap().len(), MAX_RESULTS);
    assert_eq!(browse["truncated"], true);
    let album = call(
        id,
        &json!({"op":"browse","peer":"fixture-peer","folder":"Fixture/Album"}),
    )
    .unwrap();
    assert_eq!(album["files"].as_array().unwrap().len(), 1);
    assert_eq!(album["files"][0]["path"], "Fixture\\Album\\song.flac");
    assert_eq!(album["truncated"], false);
    let received = call(
        id,
        &json!({"op":"receive","peer":"fixture-peer","path":"Fixture\\song.flac",
        "size":64,"id":"controlled-transfer"}),
    )
    .unwrap();
    let deadline = Instant::now() + Duration::from_secs(5);
    loop {
        let snapshot = call(id, &json!({"op":"status"})).unwrap();
        assert_eq!(snapshot["uploads"], 0);
        if snapshot["transfers"][0]["state"] == "Received (not imported)" {
            break;
        }
        assert!(
            Instant::now() < deadline,
            "Receive through the bridge did not finish: {snapshot}"
        );
        thread::sleep(Duration::from_millis(20));
    }
    assert_eq!(
        fs::read(received["file"].as_str().unwrap()).unwrap(),
        (0u8..64).collect::<Vec<_>>()
    );
    peer_worker.join().unwrap();
    close(id).unwrap();
    assert!(call(id, &json!({"op":"status"})).is_err());
    stopping.store(true, Ordering::Relaxed);
    server_worker.join().unwrap();
    fs::remove_dir_all(directory).unwrap();
}

#[test]
fn resume_identity_cannot_switch_to_a_different_peer_or_file() {
    let root = std::env::temp_dir().join(format!("evanna-engine-stage-{}", std::process::id()));
    fs::create_dir_all(&root).unwrap();
    let root = root.canonicalize().unwrap();
    let identity = json!({"peer":"first","path":"Album\\song.flac","size":50});
    let stage = stage_directory(&root, "job-1", &identity).unwrap();
    assert_eq!(stage_directory(&root, "job-1", &identity).unwrap(), stage);
    assert!(
        stage_directory(
            &root,
            "job-1",
            &json!({"peer":"other","path":"Album\\song.flac","size":50})
        )
        .is_err()
    );
    assert!(stage_directory(&root, "../escape", &identity).is_err());
    fs::remove_dir_all(root).unwrap();
}
