#![forbid(unsafe_code)]

use fips203::traits::SerDes;
use std::sync::atomic::{AtomicBool, Ordering};
use std::thread;
use std::time::Duration;
use wingbeat_core::crypto::{self, CT_LEN, NONCE_BYTES, SALT_BYTES, TAG_BYTES};
use wingbeat_core::dsp::{self, ReceiverDsp};
use wingbeat_core::engine::{ReceiverEngine, SenderEngine};
use wingbeat_core::reorder::{JitterEstimator, ReceiverRatchet, ReorderBuffer, ReplayWindow};
use wingbeat_core::ring;

#[test]
fn mlkem768_handshake_derives_matching_distinct_domain_keys() {
    let pin = "583920";
    let sender = crypto::SenderPqIdentity::generate(pin).expect("keygen");
    let mut kdf_salt = [0u8; SALT_BYTES];
    let mut s_nonce = [0u8; NONCE_BYTES];
    let mut c_nonce = [0u8; NONCE_BYTES];
    crypto::fill_random(&mut kdf_salt).unwrap();
    crypto::fill_random(&mut s_nonce).unwrap();
    crypto::fill_random(&mut c_nonce).unwrap();
    let udp_port = 54321u32;

    // Receiver encapsulates
    let (ct, ss_recv) = crypto::mlkem_encaps(&sender.ek_bytes).expect("encaps");
    let pin_k_recv = crypto::derive_pin_key(pin, &kdf_salt).expect("pbkdf2");
    let th_recv = crypto::compute_transcript_hash(
        &sender.ek_bytes,
        &sender.sid,
        &kdf_salt,
        &s_nonce,
        &c_nonce,
        &ct,
        udp_port,
    );
    let keys_recv =
        crypto::derive_session_keys(&ss_recv.into_bytes(), &pin_k_recv, &kdf_salt, &th_recv);
    let client_tag = crypto::compute_client_auth_tag(&keys_recv.auth_key, &th_recv);

    // Sender decapsulates
    let ss_send_bytes = crypto::mlkem_decaps(&sender.dk, &ct)
        .expect("decaps")
        .into_bytes();
    let pin_k_send = crypto::derive_pin_key(pin, &kdf_salt).expect("pbkdf2");
    let th_send = crypto::compute_transcript_hash(
        &sender.ek_bytes,
        &sender.sid,
        &kdf_salt,
        &s_nonce,
        &c_nonce,
        &ct,
        udp_port,
    );
    let keys_send = crypto::derive_session_keys(&ss_send_bytes, &pin_k_send, &kdf_salt, &th_send);

    assert_eq!(th_recv, th_send);
    assert_eq!(keys_recv.auth_key, keys_send.auth_key);
    assert_eq!(keys_recv.audio_key, keys_send.audio_key);
    assert_eq!(keys_recv.ctrl_c2s_key, keys_send.ctrl_c2s_key);
    assert_eq!(keys_recv.ctrl_s2c_key, keys_send.ctrl_s2c_key);

    let exp_client = crypto::compute_client_auth_tag(&keys_send.auth_key, &th_send);
    assert!(crypto::constant_time_eq(&client_tag, &exp_client));

    let server_tag = crypto::compute_server_auth_tag(&keys_send.auth_key, &th_send);
    let exp_server = crypto::compute_server_auth_tag(&keys_recv.auth_key, &th_recv);
    assert!(crypto::constant_time_eq(&server_tag, &exp_server));

    // Domain separation: all 4 keys pairwise distinct
    let all = [
        keys_send.auth_key,
        keys_send.audio_key,
        keys_send.ctrl_c2s_key,
        keys_send.ctrl_s2c_key,
    ];
    for i in 0..all.len() {
        for j in (i + 1)..all.len() {
            assert_ne!(all[i], all[j]);
        }
    }

    // Wrong PIN rejected
    let wrong_pin = crypto::derive_pin_key("000000", &kdf_salt).unwrap();
    let wrong_keys = crypto::derive_session_keys(&ss_send_bytes, &wrong_pin, &kdf_salt, &th_send);
    let wrong_tag = crypto::compute_client_auth_tag(&wrong_keys.auth_key, &th_send);
    assert!(!crypto::constant_time_eq(&client_tag, &wrong_tag));

    // Tampered udpPort rejected
    let bad_th = crypto::compute_transcript_hash(
        &sender.ek_bytes,
        &sender.sid,
        &kdf_salt,
        &s_nonce,
        &c_nonce,
        &ct,
        udp_port + 1,
    );
    let bad_keys = crypto::derive_session_keys(&ss_send_bytes, &pin_k_send, &kdf_salt, &bad_th);
    let bad_tag = crypto::compute_client_auth_tag(&bad_keys.auth_key, &bad_th);
    assert!(!crypto::constant_time_eq(&client_tag, &bad_tag));
}

#[test]
fn aead_and_epoch_ratchet_commit_only_after_poly1305() {
    let base_key = [0x42u8; 32];
    let sid = [1, 2, 3, 4, 5, 6, 7, 8];
    let mut ratchet = ReceiverRatchet::new(base_key, sid);
    let mut replay = ReplayWindow::default();

    let make_pkt = |key: &[u8; 32], seq: u32, pt: &[u8]| -> ([u8; 16], Vec<u8>, [u8; 16]) {
        let mut hdr = [0u8; 16];
        hdr[..4].copy_from_slice(b"WBE4");
        hdr[4..12].copy_from_slice(&sid);
        hdr[12..16].copy_from_slice(&seq.to_be_bytes());
        let mut nonce = [0u8; 12];
        nonce.copy_from_slice(&hdr[4..16]);
        let mut ct = vec![0u8; pt.len()];
        let tag = crypto::aead_encrypt_detached(key, &nonce, &hdr, pt, &mut ct);
        (hdr, ct, tag)
    };

    let pt = [0x11u8, 0x22, 0x33, 0x44];
    let mut out = [0u8; 4];

    // Tampered epoch 1 packet must NOT advance ratchet or replay window
    let mut ep1_key = base_key;
    crypto::ratchet_key(&mut ep1_key, 1, &sid);
    let (hdr1, ct1, mut bad_tag1) = make_pkt(&ep1_key, 1 << 19, &pt);
    bad_tag1[0] ^= 0xFF;
    assert!(
        ratchet
            .try_decrypt_audio(&mut replay, &hdr1, &ct1, &bad_tag1, &mut out)
            .is_none()
    );
    assert_eq!(out, [0u8; 4]);

    // Valid epoch 1 packet succeeds & commits ratchet
    let (hdr1_ok, ct1_ok, tag1_ok) = make_pkt(&ep1_key, 1 << 19, &pt);
    assert_eq!(
        ratchet.try_decrypt_audio(&mut replay, &hdr1_ok, &ct1_ok, &tag1_ok, &mut out),
        Some(1 << 19)
    );
    assert_eq!(out, pt);

    // Late epoch 0 packet (prev_epoch) still decrypts
    let (hdr0, ct0, tag0) = make_pkt(&base_key, (1 << 19) - 1, &pt);
    assert_eq!(
        ratchet.try_decrypt_audio(&mut replay, &hdr0, &ct0, &tag0, &mut out),
        Some((1 << 19) - 1)
    );

    // Replay rejected
    assert!(
        ratchet
            .try_decrypt_audio(&mut replay, &hdr0, &ct0, &tag0, &mut out)
            .is_none()
    );

    // Wrong SID rejected
    let mut wrong_sid_hdr = hdr1_ok;
    wrong_sid_hdr[4] ^= 0x01;
    assert!(
        ratchet
            .try_decrypt_audio(&mut replay, &wrong_sid_hdr, &ct1_ok, &tag1_ok, &mut out)
            .is_none()
    );
}

#[test]
fn replay_window_handles_reordering_and_old_packets() {
    let mut w = ReplayWindow::default();
    assert!(w.would_accept(100));
    w.commit(100);
    assert!(!w.would_accept(100));
    assert!(w.would_accept(99));
    w.commit(99);
    assert!(!w.would_accept(99));
    assert!(w.would_accept(37)); // 100 - 37 = 63 (in window)
    assert!(!w.would_accept(36)); // 100 - 36 = 64 (out of window)
    w.commit(200); // forward jump > 64
    assert!(!w.would_accept(100));
    assert!(w.would_accept(199));
}

#[test]
fn reorder_buffer_and_jitter_estimator() {
    let (prod, cons) = ring::stereo_ring();
    let mut reorder = ReorderBuffer::new();
    let mut jitter = JitterEstimator::default();

    // Insert packets 0, 2, 1 out of order
    reorder.insert(0, &[10, 10], 100);
    reorder.flush(100, &prod);
    assert_eq!(cons.available(), 1);

    reorder.insert(2, &[30, 30], 102);
    reorder.flush(102, &prod);
    assert_eq!(cons.available(), 1); // waiting for seq 1

    reorder.insert(1, &[20, 20], 104);
    reorder.flush(104, &prod);
    assert_eq!(cons.available(), 3); // flushed 1 and 2 in order

    let q0 = cons.peek_quad(0, 3);
    assert_eq!((q0[1].0, q0[2].0, q0[3].0), (10.0, 20.0, 30.0));

    // Gap timeout skips missing seq 3 after 8 ms and injects 1 PLC frame to keep timeline intact
    reorder.insert(4, &[50, 50], 110);
    reorder.flush(114, &prod);
    assert_eq!(cons.available(), 3);
    reorder.flush(119, &prod);
    assert_eq!(cons.available(), 5); // 3 original + 1 PLC + seq 4

    let _ = jitter.update(0, 0, 240);
    let j = jitter.update(1, 10, 240);
    assert!(j >= 0);
}

#[test]
fn reorder_buffer_injects_plc_frames_on_confirmed_loss() {
    let (prod, cons) = ring::stereo_ring();
    let mut reorder = ReorderBuffer::new();

    let pkt_samples = 480; // 240 stereo frames (5 ms)
    let mut p0 = vec![0i16; pkt_samples];
    let mut p2 = vec![0i16; pkt_samples];
    for f in 0..240 {
        p0[f * 2] = 4000;
        p0[f * 2 + 1] = -4000;
        p2[f * 2] = 2000;
        p2[f * 2 + 1] = -2000;
    }

    reorder.insert(0, &p0, 0);
    reorder.flush(0, &prod);
    assert_eq!(cons.available(), 240);

    // Packet 1 lost; packet 2 arrives and waits until REORDER_MAX_WAIT_MS (8 ms)
    reorder.insert(2, &p2, 5);
    reorder.flush(10, &prod);
    assert_eq!(cons.available(), 240);
    reorder.flush(14, &prod);
    // Timeline preserved: 240 (p0) + 240 (PLC for p1) + 240 (p2)
    assert_eq!(cons.available(), 720);

    let [_, (plc_l, plc_r), _, _] = cons.peek_quad(240, 720);
    assert!(plc_l > 0.0 && plc_l < 4000.0);
    assert!(plc_r < 0.0 && plc_r > -4000.0);
}

#[test]
fn spsc_ring_multithreaded_and_catmull_rom() {
    let (prod, cons) = ring::stereo_ring();
    let total = 20_000usize;

    let p_thread = thread::spawn(move || {
        let mut written = 0usize;
        while written < total {
            let s = (written & 0x3FFF) as i16;
            let frame = [s, -s];
            written += prod.push(&frame);
        }
    });

    let mut read = 0usize;
    while read < total {
        let avail = cons.available();
        if avail > 0 {
            let [_, (l, r), _, _] = cons.peek_quad(0, avail);
            let expected = (read & 0x3FFF) as f32;
            assert_eq!(l, expected);
            assert_eq!(r, -expected);
            cons.advance(1);
            read += 1;
        }
    }
    p_thread.join().unwrap();
    assert_eq!(cons.available(), 0);

    let mid = dsp::catmull_rom(0.0, 10.0, 20.0, 30.0, 0.5);
    assert!((mid - 15.0).abs() < 0.001);
}

#[test]
fn receiver_dsp_fade_in_and_plc_underrun() {
    let (prod, cons) = ring::stereo_ring();
    let priming = AtomicBool::new(true);
    let mut dsp = ReceiverDsp::new(1.0);
    let mut out = [0i16; 96 * 2];

    let (lvl, bms) = dsp.render_frames(&cons, &mut out, 5, 0, 1.0, &priming);
    assert_eq!((lvl, bms), (0, 0));
    assert!(out.iter().all(|&s| s == 0));

    let mut src = Vec::with_capacity(240 * 2);
    for _ in 0..240 {
        src.push(10_000i16);
        src.push(-10_000i16);
    }
    prod.push(&src);

    let (lvl2, _) = dsp.render_frames(&cons, &mut out, 5, 0, 1.0, &priming);
    assert!(lvl2 > 0);
    assert!(out[0].abs() < 1_000);
    assert!(out[60 * 2].abs() > 8_000);

    let mut out2 = [0i16; 200 * 2];
    let _ = dsp.render_frames(&cons, &mut out2, 5, 0, 1.0, &priming);
    assert!(priming.load(Ordering::Relaxed));
}

#[test]
fn adaptive_jitter_buffer_scales_with_jitter_and_overflow_crossfades() {
    let (prod, cons) = ring::stereo_ring();
    let priming = AtomicBool::new(false);
    let mut dsp = ReceiverDsp::new(1.0);
    let mut out = [0i16; 192 * 2];

    // Push enough audio to stay non-priming and trigger overflow trim (> target + 2400)
    let mut src = vec![0i16; 4000 * 2];
    for f in 0..4000 {
        src[f * 2] = 6000;
        src[f * 2 + 1] = -6000;
    }
    prod.push(&src);

    // High jitter pushes adaptive target upward smoothly
    let init = dsp.adaptive_target_ms;
    for _ in 0..10 {
        let _ = dsp.render_frames(&cons, &mut out, 5, 10, 1.0, &priming);
    }
    assert!(dsp.adaptive_target_ms > init + 5.0);

    // Manual delay change snaps target immediately
    let _ = dsp.render_frames(&cons, &mut out, 40, 2, 1.0, &priming);
    assert!((dsp.adaptive_target_ms - 40.0).abs() < 0.001);
}

#[test]
fn sender_pin_rotation_rejects_old_pin_and_accepts_new_pin() {
    let mut sender = SenderEngine::new();
    let (pk, sid) = sender.start(0, "111222").expect("sender start");
    let s_port = sender.local_port().expect("sender port");

    assert!(!sender.rotate_pin("12ab")); // invalid PIN rejected
    assert!(sender.rotate_pin("999888"));

    let mut recv_old = ReceiverEngine::new();
    let r_port_old = recv_old.open().expect("recv old open");
    let mut kdf_salt = [0u8; SALT_BYTES];
    let mut s_nonce = [0u8; NONCE_BYTES];
    crypto::fill_random(&mut kdf_salt).unwrap();
    crypto::fill_random(&mut s_nonce).unwrap();

    let blob_old = recv_old
        .handshake_begin(
            [127, 0, 0, 1],
            s_port,
            r_port_old,
            "111222",
            &pk,
            &sid,
            &kdf_salt,
            &s_nonce,
        )
        .expect("old begin");
    let ct: [u8; CT_LEN] = blob_old[..CT_LEN].try_into().unwrap();
    let c_nonce: [u8; NONCE_BYTES] = blob_old[CT_LEN..CT_LEN + NONCE_BYTES].try_into().unwrap();
    let c_tag: [u8; TAG_BYTES] = blob_old[CT_LEN + NONCE_BYTES..].try_into().unwrap();
    assert!(
        sender
            .accept_handshake(
                [127, 0, 0, 1],
                r_port_old,
                &kdf_salt,
                &s_nonce,
                &c_nonce,
                &ct,
                &c_tag
            )
            .is_none()
    );

    let blob_new = recv_old
        .handshake_begin(
            [127, 0, 0, 1],
            s_port,
            r_port_old,
            "999888",
            &pk,
            &sid,
            &kdf_salt,
            &s_nonce,
        )
        .expect("new begin");
    let ct2: [u8; CT_LEN] = blob_new[..CT_LEN].try_into().unwrap();
    let c_nonce2: [u8; NONCE_BYTES] = blob_new[CT_LEN..CT_LEN + NONCE_BYTES].try_into().unwrap();
    let c_tag2: [u8; TAG_BYTES] = blob_new[CT_LEN + NONCE_BYTES..].try_into().unwrap();
    assert!(
        sender
            .accept_handshake(
                [127, 0, 0, 1],
                r_port_old,
                &kdf_salt,
                &s_nonce,
                &c_nonce2,
                &ct2,
                &c_tag2
            )
            .is_some()
    );

    recv_old.stop();
    sender.stop();
}

#[test]
fn end_to_end_sender_receiver_loopback() {
    let pin = "135790";
    let mut sender = SenderEngine::new();
    let (pk, sid) = sender.start(0, pin).expect("sender start");
    let s_port = sender.local_port().expect("sender port");

    let mut recv = ReceiverEngine::new();
    let r_port = recv.open().expect("recv open");
    recv.set_delay_ms(2);

    let mut kdf_salt = [0u8; SALT_BYTES];
    let mut s_nonce = [0u8; NONCE_BYTES];
    crypto::fill_random(&mut kdf_salt).unwrap();
    crypto::fill_random(&mut s_nonce).unwrap();

    let blob = recv
        .handshake_begin(
            [127, 0, 0, 1],
            s_port,
            r_port,
            pin,
            &pk,
            &sid,
            &kdf_salt,
            &s_nonce,
        )
        .expect("hs begin");
    assert_eq!(blob.len(), CT_LEN + NONCE_BYTES + TAG_BYTES);

    let ct: [u8; CT_LEN] = blob[..CT_LEN].try_into().unwrap();
    let c_nonce: [u8; NONCE_BYTES] = blob[CT_LEN..CT_LEN + NONCE_BYTES].try_into().unwrap();
    let c_tag: [u8; TAG_BYTES] = blob[CT_LEN + NONCE_BYTES..].try_into().unwrap();

    let s_tag = sender
        .accept_handshake(
            [127, 0, 0, 1],
            r_port,
            &kdf_salt,
            &s_nonce,
            &c_nonce,
            &ct,
            &c_tag,
        )
        .expect("hs accept");
    assert!(recv.handshake_finish(&s_tag));

    let mut pcm = [0u8; 480];
    for f in 0..120 {
        let v = ((f * 200) as i16).to_le_bytes();
        pcm[f * 4] = v[0];
        pcm[f * 4 + 1] = v[1];
        pcm[f * 4 + 2] = v[0];
        pcm[f * 4 + 3] = v[1];
    }
    for _ in 0..8 {
        let res = sender.send_audio(&pcm);
        assert_eq!(res >> 8, 1);
    }

    let mut out = [0i16; 96 * 2];
    let mut lvl = 0;
    for _ in 0..25 {
        thread::sleep(Duration::from_millis(20));
        let (l, _) = recv.render_audio(&mut out);
        if l > 0 {
            lvl = l;
            break;
        }
    }
    assert!(
        lvl > 0,
        "expected decoded loopback audio level > 0; stats={:?}",
        recv.stats()
    );

    recv.stop();
    sender.stop();
}

#[test]
fn loopback_handles_5ms_packets_and_measures_rtt() {
    let pin = "246810";
    let mut sender = SenderEngine::new();
    let (pk, sid) = sender.start(0, pin).expect("sender start");
    let s_port = sender.local_port().expect("sender port");

    let mut recv = ReceiverEngine::new();
    let r_port = recv.open().expect("recv open");
    recv.set_delay_ms(5);

    let mut kdf_salt = [0u8; SALT_BYTES];
    let mut s_nonce = [0u8; NONCE_BYTES];
    crypto::fill_random(&mut kdf_salt).unwrap();
    crypto::fill_random(&mut s_nonce).unwrap();

    let blob = recv
        .handshake_begin(
            [127, 0, 0, 1],
            s_port,
            r_port,
            pin,
            &pk,
            &sid,
            &kdf_salt,
            &s_nonce,
        )
        .expect("hs begin");
    let ct: [u8; CT_LEN] = blob[..CT_LEN].try_into().unwrap();
    let c_nonce: [u8; NONCE_BYTES] = blob[CT_LEN..CT_LEN + NONCE_BYTES].try_into().unwrap();
    let c_tag: [u8; TAG_BYTES] = blob[CT_LEN + NONCE_BYTES..].try_into().unwrap();

    let s_tag = sender
        .accept_handshake(
            [127, 0, 0, 1],
            r_port,
            &kdf_salt,
            &s_nonce,
            &c_nonce,
            &ct,
            &c_tag,
        )
        .expect("hs accept");
    assert!(recv.handshake_finish(&s_tag));

    // 5 ms stereo PCM packets (240 frames = 960 bytes)
    let mut pcm = [0u8; 960];
    for f in 0..240 {
        let v = ((f * 100) as i16).to_le_bytes();
        pcm[f * 4] = v[0];
        pcm[f * 4 + 1] = v[1];
        pcm[f * 4 + 2] = v[0];
        pcm[f * 4 + 3] = v[1];
    }
    for _ in 0..6 {
        let res = sender.send_audio(&pcm);
        assert_eq!(res >> 8, 1);
    }

    let mut out = [0i16; 192 * 2];
    let mut lvl = 0;
    for _ in 0..30 {
        thread::sleep(Duration::from_millis(20));
        let (l, _) = recv.render_audio(&mut out);
        if l > 0 {
            lvl = l;
            break;
        }
    }
    assert!(lvl > 0, "expected decoded 5 ms audio level > 0");
    // Microsecond RTT ping-pong should have completed at least once within ~600 ms
    let stats = recv.stats();
    assert!(
        stats[4] >= 0 && stats[4] < 500,
        "unexpected RTT stats: {:?}",
        stats
    );

    recv.stop();
    sender.stop();
}
