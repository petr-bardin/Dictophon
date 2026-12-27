//! JNI entry points for ru.example.meetingrecorder.AurelCore. Never expose raw
//! pointers as handles: closing twice, cancellation and stale IDs are safe.
use super::Engine;
use jni::objects::{JFloatArray, JObject, JString};
use jni::sys::{jint, jlong, jstring};
use jni::JNIEnv;
use std::collections::HashMap;
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::ptr::null_mut;
use std::sync::atomic::{AtomicI64, Ordering};
use std::sync::{Arc, LazyLock, Mutex, MutexGuard};

type Streams = HashMap<jlong, Arc<Mutex<Engine>>>;
static STREAMS: LazyLock<Mutex<Streams>> = LazyLock::new(|| Mutex::new(HashMap::new()));
static NEXT_ID: AtomicI64 = AtomicI64::new(1);

fn streams() -> MutexGuard<'static, Streams> {
    STREAMS.lock().unwrap_or_else(|e| e.into_inner())
}

fn invoke<T>(mut env: JNIEnv, fallback: T, f: impl FnOnce(&mut JNIEnv) -> Result<T, String>) -> T {
    let message = match catch_unwind(AssertUnwindSafe(|| f(&mut env))) {
        Ok(Ok(value)) => return value,
        Ok(Err(message)) => message,
        Err(_) => "Ошибка ядра распознавания".to_owned(),
    };
    if matches!(env.exception_check(), Ok(false)) {
        let _ = env.throw_new("java/lang/IllegalStateException", message);
    }
    fallback
}

fn read(env: &mut JNIEnv, s: &JString) -> Result<String, String> {
    env.get_string(s).map(Into::into).map_err(|e| e.to_string())
}

#[no_mangle]
pub extern "system" fn Java_ru_example_meetingrecorder_AurelCore_create(
    env: JNIEnv,
    _this: JObject,
    model: JString,
    vad: JString,
    context: JString,
    rate: jint,
    channels: jint,
) -> jlong {
    invoke(env, 0, |env| {
        let model = read(env, &model)?;
        let vad = read(env, &vad)?;
        let context = read(env, &context)?;
        let engine = Engine::new(&model, &vad, &context, rate, channels)?;
        let id = NEXT_ID.fetch_add(1, Ordering::Relaxed);
        streams().insert(id, Arc::new(Mutex::new(engine)));
        Ok(id)
    })
}

fn process(env: &JNIEnv, id: jlong, input: Option<&[f32]>) -> Result<jstring, String> {
    let stream = streams()
        .get(&id)
        .cloned()
        .ok_or("Сеанс распознавания закрыт")?;
    let result = stream
        .lock()
        .map_err(|_| "Сеанс распознавания повреждён")?
        .process(input)?;
    env.new_string(result)
        .map(|s| s.into_raw())
        .map_err(|e| e.to_string())
}

#[no_mangle]
pub extern "system" fn Java_ru_example_meetingrecorder_AurelCore_push(
    env: JNIEnv,
    _this: JObject,
    id: jlong,
    pcm: JFloatArray,
) -> jstring {
    invoke(env, null_mut(), |env| {
        let len = env.get_array_length(&pcm).map_err(|e| e.to_string())?;
        if !(0..=2_000_000).contains(&len) {
            return Err("Слишком большой блок PCM".into());
        }
        let mut data = vec![0.0; len as usize];
        if len != 0 {
            env.get_float_array_region(&pcm, 0, &mut data)
                .map_err(|e| e.to_string())?;
        }
        process(env, id, Some(&data))
    })
}

#[no_mangle]
pub extern "system" fn Java_ru_example_meetingrecorder_AurelCore_finish(
    env: JNIEnv,
    _this: JObject,
    id: jlong,
) -> jstring {
    invoke(env, null_mut(), |env| process(env, id, None))
}

#[no_mangle]
pub extern "system" fn Java_ru_example_meetingrecorder_AurelCore_destroy(
    env: JNIEnv,
    _this: JObject,
    id: jlong,
) {
    invoke(env, (), |_| {
        let removed = streams().remove(&id);
        drop(removed);
        Ok(())
    });
}
