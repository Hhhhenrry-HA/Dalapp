//! A test-only JNI entry. Handles are opaque numbers valid for one call, never raw pointers.
//! No device service, customer database or general-purpose command bridge is registered.
use dalapp_kernel::{Error, Model, ModelInput, ModelReply, Phase, Result};
use dalapp_probe::{Lab, Sample, journey};
use jni::{
    JNIEnv,
    objects::{GlobalRef, JClass, JObject, JString, JValue},
    sys::{jboolean, jbyteArray, jint, jlong},
};
use std::{
    cell::RefCell,
    collections::HashMap,
    panic::{AssertUnwindSafe, catch_unwind},
    path::PathBuf,
    sync::{
        Arc, LazyLock, Mutex,
        atomic::{AtomicI64, Ordering},
    },
};

struct Session {
    lab: Lab,
    run: i64,
    observer: Mutex<Option<GlobalRef>>,
    _files: tempfile::TempDir,
}
static NEXT: AtomicI64 = AtomicI64::new(1);
static ACTIVE: LazyLock<Mutex<HashMap<i64, Arc<Session>>>> = LazyLock::new(Default::default);

struct Registration(i64);
impl Drop for Registration {
    fn drop(&mut self) {
        ACTIVE
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .remove(&self.0);
    }
}

fn session(id: jlong) -> Result<Arc<Session>> {
    ACTIVE
        .lock()
        .map_err(|_| Error::Poisoned)?
        .get(&id)
        .cloned()
        .ok_or(Error::Denied)
}

fn guarded<T: Default>(env: &mut JNIEnv, call: impl FnOnce(&mut JNIEnv) -> Result<T>) -> T {
    match catch_unwind(AssertUnwindSafe(|| call(env))) {
        Ok(Ok(result)) => result,
        _ => {
            // Preserve an exception raised by the caller's callback. Never unwind through JNI.
            if matches!(env.exception_check(), Ok(false)) {
                let _ = env.throw_new("java/lang/IllegalStateException", "probe operation failed");
            }
            T::default()
        }
    }
}

fn notify(env: &mut JNIEnv, id: i64, state: &Session) -> Result<()> {
    let reference = state.observer.lock().map_err(|_| Error::Poisoned)?.clone();
    // No mutex spans the callback: Java may unsubscribe or request cancellation here.
    if let Some(reference) = reference {
        env.call_method(reference.as_obj(), "onChange", "(J)V", &[JValue::Long(id)])
            .map_err(|_| Error::Invalid)?;
    }
    Ok(())
}

struct InFlight<'a, 'local> {
    env: RefCell<&'a mut JNIEnv<'local>>,
    id: i64,
    state: &'a Session,
}
impl Model for InFlight<'_, '_> {
    fn generate(
        &self,
        operation: &str,
        input: ModelInput,
        cancelled: &dyn Fn() -> bool,
    ) -> Result<ModelReply> {
        notify(&mut self.env.borrow_mut(), self.id, self.state)?;
        // The probe service can confirm a request even if the caller just cancelled.
        if cancelled() {
            return Ok(ModelReply {
                document: input.source,
                receipt: operation.into(),
            });
        }
        self.state.lab.service.generate(operation, input, cancelled)
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dalapp_probe_NativeProbe_exercise(
    mut env: JNIEnv,
    _class: JClass,
    root: JString,
    observer: JObject,
    forwarded: jboolean,
) -> jboolean {
    guarded(&mut env, |env| {
        let parent = PathBuf::from(String::from(
            env.get_string(&root).map_err(|_| Error::Invalid)?,
        ));
        let files = tempfile::tempdir_in(parent)?;
        journey(tempfile::tempdir_in(files.path())?.path(), forwarded != 0)?;
        let mut sample = Sample::load();
        sample.minutes.push_str(&"x".repeat(70000));
        let lab = Lab::create(files.path(), &sample, 1)?;
        let run = lab.direct(&lab.submit)?;
        let subscription = env.new_global_ref(&observer).map_err(|_| Error::Invalid)?;
        let state = Arc::new(Session {
            lab,
            run,
            observer: Mutex::new(Some(subscription)),
            _files: files,
        });
        let id = NEXT.fetch_add(1, Ordering::Relaxed);
        ACTIVE
            .lock()
            .map_err(|_| Error::Poisoned)?
            .insert(id, state.clone());
        let _registration = Registration(id);
        let lab = &state.lab;
        let outcome = lab.home.prepare(
            run,
            &InFlight {
                env: RefCell::new(env),
                id,
                state: &state,
            },
        )?;
        notify(env, id, &state)?;
        if outcome == Phase::Stopped {
            return Ok(0);
        }
        let ticket = lab.home.preview(&lab.owner, run)?.ticket;
        let version = lab
            .home
            .decide(&lab.owner, &ticket, true)?
            .ok_or(Error::Stale)?
            .commit()?;
        notify(env, id, &state)?;
        let digest = env
            .new_string(&version.digest)
            .map_err(|_| Error::Invalid)?;
        env.call_method(
            &observer,
            "onResult",
            "(JILjava/lang/String;)V",
            &[
                JValue::Long(id),
                JValue::Int(version.bytes as jint),
                JValue::Object(&digest),
            ],
        )
        .map_err(|_| Error::Invalid)?;
        Ok(1)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dalapp_probe_NativeProbe_restart(
    mut env: JNIEnv,
    _class: JClass,
    root: JString,
    index: jint,
    verify: jboolean,
) {
    guarded(&mut env, |env| {
        let n: usize = index.try_into().map_err(|_| Error::Invalid)?;
        let parent = PathBuf::from(String::from(
            env.get_string(&root).map_err(|_| Error::Invalid)?,
        ));
        let root = parent.join(format!("restart-{n}"));
        if verify != 0 {
            dalapp_probe::recovery::verify(&root, n)
        } else {
            std::fs::create_dir(&root)?;
            dalapp_probe::recovery::worker(&root, n)
        }
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dalapp_probe_NativeProbe_unsubscribe(
    mut env: JNIEnv,
    _class: JClass,
    id: jlong,
) {
    guarded(&mut env, |_| {
        session(id)?
            .observer
            .lock()
            .map_err(|_| Error::Poisoned)?
            .take();
        Ok(())
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dalapp_probe_NativeProbe_stop(
    mut env: JNIEnv,
    _class: JClass,
    id: jlong,
) {
    guarded(&mut env, |_| {
        let s = session(id)?;
        s.lab.home.stop(&s.lab.owner, s.run)?;
        Ok(())
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dalapp_probe_NativeProbe_readChunk(
    mut env: JNIEnv,
    _class: JClass,
    id: jlong,
    offset: jint,
) -> jbyteArray {
    guarded(&mut env, |env| {
        let s = session(id)?;
        let lab = &s.lab;
        let version = lab
            .home
            .status(&lab.owner, s.run)?
            .delivery
            .ok_or(Error::Missing)?;
        let part = lab.home.chunk(
            &lab.owner,
            &lab.target,
            &version,
            offset.try_into().map_err(|_| Error::Invalid)?,
        )?;
        Ok(env
            .byte_array_from_slice(&part)
            .map_err(|_| Error::Invalid)?
            .into_raw())
    })
}
