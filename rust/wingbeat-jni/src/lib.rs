//! Minimal safe JNI bridge for `com.shareaudio.offline.AudioEngine`.
//! Zero `unsafe` blocks, `unsafe fn`, or raw pointers appear in this file.
//! Only `#[jni::jni_mangle]` expands to `#[export_name]` as required by Android `System.loadLibrary`.

use jni::Env;
use jni::EnvUnowned;
use jni::errors::LogErrorAndDefault;
use jni::errors::Result as JniResult;
use jni::objects::{JByteArray, JClass, JIntArray, JShortArray, JString};
use jni::sys::{jboolean, jfloat, jint};
use std::sync::{Arc, Mutex, OnceLock};
use wingbeat_core::crypto::{CT_LEN, EK_LEN, NONCE_BYTES, SALT_BYTES, SID_BYTES, TAG_BYTES};
use wingbeat_core::engine::{ReceiverEngine, ReceiverPlayer, SenderEngine};
use wingbeat_core::reorder::MAX_PCM_BYTES;
use zeroize::{Zeroize, Zeroizing};

static SENDER: OnceLock<Mutex<SenderEngine>> = OnceLock::new();
static RECEIVER: OnceLock<Mutex<ReceiverEngine>> = OnceLock::new();
static RECEIVER_PLAYER: OnceLock<Arc<Mutex<Option<ReceiverPlayer>>>> = OnceLock::new();

fn sender() -> &'static Mutex<SenderEngine> {
    SENDER.get_or_init(|| Mutex::new(SenderEngine::new()))
}

fn receiver() -> &'static Mutex<ReceiverEngine> {
    RECEIVER.get_or_init(|| Mutex::new(ReceiverEngine::new()))
}

fn receiver_player() -> &'static Arc<Mutex<Option<ReceiverPlayer>>> {
    RECEIVER_PLAYER.get_or_init(|| receiver().lock().expect("receiver mutex").player_handle())
}

fn read_bytes<const N: usize>(env: &Env<'_>, arr: &JByteArray<'_>) -> Option<[u8; N]> {
    let len = arr.len(env).ok()?;
    if len != N {
        return None;
    }
    let mut tmp = [0i8; N];
    arr.get_region(env, 0, &mut tmp).ok()?;
    let mut out = [0u8; N];
    for (dst, &src) in out.iter_mut().zip(tmp.iter()) {
        *dst = src as u8;
    }
    Some(out)
}

fn read_pin(env: &Env<'_>, s: &JString<'_>) -> Option<Zeroizing<String>> {
    if s.is_null() {
        return None;
    }
    let chars = s.mutf8_chars(env).ok()?;
    let owned = chars.to_str().into_owned();
    Some(Zeroizing::new(owned))
}

#[jni::jni_mangle("com.shareaudio.offline.AudioEngine")]
pub fn native_sender_start<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _cls: JClass<'local>,
    port: jint,
    pin: JString<'local>,
) -> JByteArray<'local> {
    unowned_env
        .with_env(|env| -> JniResult<JByteArray<'local>> {
            if !(1..=65_535).contains(&port) {
                return Ok(JByteArray::default());
            }
            let Some(pin_str) = read_pin(env, &pin) else {
                return Ok(JByteArray::default());
            };
            let Ok(mut guard) = sender().lock() else {
                return Ok(JByteArray::default());
            };
            match guard.start(port as u16, &pin_str) {
                Ok((pk, sid)) => {
                    let mut combined = [0u8; EK_LEN + SID_BYTES];
                    combined[..EK_LEN].copy_from_slice(&pk);
                    combined[EK_LEN..].copy_from_slice(&sid);
                    env.byte_array_from_slice(&combined)
                }
                Err(_) => Ok(JByteArray::default()),
            }
        })
        .resolve::<LogErrorAndDefault>()
}

#[jni::jni_mangle("com.shareaudio.offline.AudioEngine")]
pub fn native_sender_rotate_pin<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _cls: JClass<'local>,
    new_pin: JString<'local>,
) -> jboolean {
    unowned_env
        .with_env(|env| -> JniResult<jboolean> {
            let Some(pin_str) = read_pin(env, &new_pin) else {
                return Ok(false);
            };
            let Ok(mut guard) = sender().lock() else {
                return Ok(false);
            };
            Ok(guard.rotate_pin(&pin_str))
        })
        .resolve::<LogErrorAndDefault>()
}

#[allow(clippy::too_many_arguments)]
#[jni::jni_mangle("com.shareaudio.offline.AudioEngine")]
pub fn native_sender_handshake_accept<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _cls: JClass<'local>,
    ip4: JByteArray<'local>,
    udp_port: jint,
    kdf_salt: JByteArray<'local>,
    s_nonce: JByteArray<'local>,
    c_nonce: JByteArray<'local>,
    ct: JByteArray<'local>,
    client_tag: JByteArray<'local>,
) -> JByteArray<'local> {
    unowned_env
        .with_env(|env| -> JniResult<JByteArray<'local>> {
            if !(1..=65_535).contains(&udp_port) {
                return Ok(JByteArray::default());
            }
            let (Some(ip), Some(salt), Some(sn), Some(cn), Some(ct_b), Some(ctag)) = (
                read_bytes::<4>(env, &ip4),
                read_bytes::<SALT_BYTES>(env, &kdf_salt),
                read_bytes::<NONCE_BYTES>(env, &s_nonce),
                read_bytes::<NONCE_BYTES>(env, &c_nonce),
                read_bytes::<CT_LEN>(env, &ct),
                read_bytes::<TAG_BYTES>(env, &client_tag),
            ) else {
                return Ok(JByteArray::default());
            };
            let Ok(mut guard) = sender().lock() else {
                return Ok(JByteArray::default());
            };
            match guard.accept_handshake(ip, udp_port as u16, &salt, &sn, &cn, &ct_b, &ctag) {
                Some(server_tag) => env.byte_array_from_slice(&server_tag),
                None => Ok(JByteArray::default()),
            }
        })
        .resolve::<LogErrorAndDefault>()
}

#[jni::jni_mangle("com.shareaudio.offline.AudioEngine")]
pub fn native_send_audio<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _cls: JClass<'local>,
    pcm_arr: JByteArray<'local>,
    len: jint,
) -> jint {
    unowned_env
        .with_env(|env| -> JniResult<jint> {
            if len <= 0 || len as usize > MAX_PCM_BYTES {
                return Ok(0);
            }
            let n = len as usize;
            let arr_len = pcm_arr.len(env)?;
            if n > arr_len {
                return Ok(0);
            }
            let mut tmp_i8 = [0i8; MAX_PCM_BYTES];
            pcm_arr.get_region(env, 0, &mut tmp_i8[..n])?;
            let mut pcm_u8 = [0u8; MAX_PCM_BYTES];
            for (dst, &src) in pcm_u8[..n].iter_mut().zip(tmp_i8[..n].iter()) {
                *dst = src as u8;
            }
            let res = match sender().lock() {
                Ok(mut guard) => guard.send_audio(&pcm_u8[..n]),
                Err(_) => 0,
            };
            tmp_i8[..n].zeroize();
            pcm_u8[..n].zeroize();
            Ok(res)
        })
        .resolve::<LogErrorAndDefault>()
}

#[jni::jni_mangle("com.shareaudio.offline.AudioEngine")]
pub fn native_sender_stop<'local>(mut unowned_env: EnvUnowned<'local>, _cls: JClass<'local>) {
    unowned_env
        .with_env(|_env| -> JniResult<()> {
            if let Ok(mut guard) = sender().lock() {
                guard.stop();
            }
            Ok(())
        })
        .resolve::<LogErrorAndDefault>()
}

#[jni::jni_mangle("com.shareaudio.offline.AudioEngine")]
pub fn native_receiver_open<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _cls: JClass<'local>,
) -> jint {
    unowned_env
        .with_env(|_env| -> JniResult<jint> {
            let Ok(mut guard) = receiver().lock() else {
                return Ok(-1);
            };
            Ok(guard.open().map(i32::from).unwrap_or(-1))
        })
        .resolve::<LogErrorAndDefault>()
}

#[allow(clippy::too_many_arguments)]
#[jni::jni_mangle("com.shareaudio.offline.AudioEngine")]
pub fn native_receiver_handshake_begin<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _cls: JClass<'local>,
    sender_ip4: JByteArray<'local>,
    sender_audio_port: jint,
    local_udp_port: jint,
    pin: JString<'local>,
    pk: JByteArray<'local>,
    sid: JByteArray<'local>,
    kdf_salt: JByteArray<'local>,
    s_nonce: JByteArray<'local>,
) -> JByteArray<'local> {
    unowned_env
        .with_env(|env| -> JniResult<JByteArray<'local>> {
            if !(1..=65_535).contains(&sender_audio_port) || !(1..=65_535).contains(&local_udp_port)
            {
                return Ok(JByteArray::default());
            }
            let (Some(ip), Some(pin_str), Some(pk_b), Some(sid_b), Some(salt), Some(sn)) = (
                read_bytes::<4>(env, &sender_ip4),
                read_pin(env, &pin),
                read_bytes::<EK_LEN>(env, &pk),
                read_bytes::<SID_BYTES>(env, &sid),
                read_bytes::<SALT_BYTES>(env, &kdf_salt),
                read_bytes::<NONCE_BYTES>(env, &s_nonce),
            ) else {
                return Ok(JByteArray::default());
            };
            let Ok(mut guard) = receiver().lock() else {
                return Ok(JByteArray::default());
            };
            match guard.handshake_begin(
                ip,
                sender_audio_port as u16,
                local_udp_port as u16,
                &pin_str,
                &pk_b,
                &sid_b,
                &salt,
                &sn,
            ) {
                Some(blob) => env.byte_array_from_slice(&blob),
                None => Ok(JByteArray::default()),
            }
        })
        .resolve::<LogErrorAndDefault>()
}

#[jni::jni_mangle("com.shareaudio.offline.AudioEngine")]
pub fn native_receiver_handshake_finish<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _cls: JClass<'local>,
    server_tag: JByteArray<'local>,
) -> jboolean {
    unowned_env
        .with_env(|env| -> JniResult<jboolean> {
            let Some(stag) = read_bytes::<TAG_BYTES>(env, &server_tag) else {
                return Ok(false);
            };
            let ok = match receiver().lock() {
                Ok(mut guard) => guard.handshake_finish(&stag),
                Err(_) => false,
            };
            // Warm the separate player Arc handle once initialized
            if ok {
                let _ = receiver_player();
            }
            Ok(ok)
        })
        .resolve::<LogErrorAndDefault>()
}

#[jni::jni_mangle("com.shareaudio.offline.AudioEngine")]
pub fn native_receiver_render<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _cls: JClass<'local>,
    out_pcm: JShortArray<'local>,
) -> jint {
    unowned_env
        .with_env(|env| -> JniResult<jint> {
            let max_len = 1024usize;
            let len = out_pcm.len(env)?.min(max_len);
            let n = len & !1; // Even sample count (stereo L/R pairs)
            if n == 0 {
                return Ok(0);
            }
            let mut stack_buf = [0i16; 1024];
            if let Ok(mut guard) = receiver_player().lock()
                && let Some(ref mut player) = *guard
            {
                let _ = player.render(&mut stack_buf[..n]);
            }
            out_pcm.set_region(env, 0, &stack_buf[..n])?;
            Ok(n as jint)
        })
        .resolve::<LogErrorAndDefault>()
}

#[jni::jni_mangle("com.shareaudio.offline.AudioEngine")]
pub fn native_set_sender_gain<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _cls: JClass<'local>,
    gain: jfloat,
) {
    unowned_env
        .with_env(|_env| -> JniResult<()> {
            if let Ok(guard) = sender().lock() {
                guard.set_gain(gain);
            }
            Ok(())
        })
        .resolve::<LogErrorAndDefault>()
}

#[jni::jni_mangle("com.shareaudio.offline.AudioEngine")]
pub fn native_set_receiver_gain<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _cls: JClass<'local>,
    gain: jfloat,
) {
    unowned_env
        .with_env(|_env| -> JniResult<()> {
            if let Ok(guard) = receiver().lock() {
                guard.set_gain(gain);
            }
            Ok(())
        })
        .resolve::<LogErrorAndDefault>()
}

#[jni::jni_mangle("com.shareaudio.offline.AudioEngine")]
pub fn native_set_delay_ms<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _cls: JClass<'local>,
    ms: jint,
) {
    unowned_env
        .with_env(|_env| -> JniResult<()> {
            if let Ok(guard) = receiver().lock() {
                guard.set_delay_ms(ms);
            }
            Ok(())
        })
        .resolve::<LogErrorAndDefault>()
}

#[jni::jni_mangle("com.shareaudio.offline.AudioEngine")]
pub fn native_get_receiver_stats<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _cls: JClass<'local>,
    out_arr: JIntArray<'local>,
) {
    unowned_env
        .with_env(|env| -> JniResult<()> {
            if out_arr.len(env)? < 6 {
                return Ok(());
            }
            let vals = match receiver().lock() {
                Ok(guard) => guard.stats(),
                Err(_) => [0; 6],
            };
            out_arr.set_region(env, 0, &vals)?;
            Ok(())
        })
        .resolve::<LogErrorAndDefault>()
}

#[jni::jni_mangle("com.shareaudio.offline.AudioEngine")]
pub fn native_receiver_stop<'local>(mut unowned_env: EnvUnowned<'local>, _cls: JClass<'local>) {
    unowned_env
        .with_env(|_env| -> JniResult<()> {
            if let Ok(mut guard) = receiver().lock() {
                guard.stop();
            }
            Ok(())
        })
        .resolve::<LogErrorAndDefault>()
}
