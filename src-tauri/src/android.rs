//! Android-only setup.

/// TLS: reqwest checks server certificates with rustls-platform-verifier, which on
/// Android asks the system's trust store through Java (its Kotlin half is added in
/// gen/android). It must be given the app's context before the first https request,
/// or that request panics (and release builds abort): Tern closed right after "Sign
/// in" on a real server. Tauri has already set up the NDK context by now.
#[allow(unsafe_code)] // the JNI handles come as raw pointers from ndk-context
pub fn init_tls() {
    let ctx = ndk_context::android_context();
    // SAFETY: Tauri initialised ndk-context with this process's VM and application
    // context; both stay valid for the life of the process.
    let vm = unsafe { jni::JavaVM::from_raw(ctx.vm().cast()) };
    let result = vm.attach_current_thread(|env| -> Result<(), jni::errors::Error> {
        // SAFETY: a valid global reference to the application context (see above).
        let context = unsafe { jni::objects::JObject::from_raw(env, ctx.context().cast()) };
        rustls_platform_verifier::android::init_with_env(env, context)
    });
    if let Err(e) = result {
        eprintln!("TLS setup: {e}");
    }
}

/// Whether the active network costs data (mobile data, a hotspot): Android's own
/// judgement (`ConnectivityManager.isActiveNetworkMetered`). Unknown counts as metered.
#[allow(unsafe_code)] // the JNI handles come as raw pointers from ndk-context
pub fn network_metered() -> bool {
    use jni::objects::{JObject, JValue};
    use jni::{jni_sig, jni_str};
    let ctx = ndk_context::android_context();
    // SAFETY: as in `init_tls`.
    let vm = unsafe { jni::JavaVM::from_raw(ctx.vm().cast()) };
    let result = vm.attach_current_thread(|env| -> Result<bool, jni::errors::Error> {
        // SAFETY: a valid global reference to the application context.
        let context = unsafe { JObject::from_raw(env, ctx.context().cast()) };
        let name = env.new_string("connectivity")?;
        let manager = env
            .call_method(
                &context,
                jni_str!("getSystemService"),
                jni_sig!("(Ljava/lang/String;)Ljava/lang/Object;"),
                &[JValue::Object(&name)],
            )?
            .l()?;
        if manager.is_null() {
            return Ok(true);
        }
        let metered = env
            .call_method(
                &manager,
                jni_str!("isActiveNetworkMetered"),
                jni_sig!("()Z"),
                &[],
            )?
            .z();
        if env.exception_check() {
            env.exception_clear();
            return Ok(true);
        }
        metered
    });
    result.unwrap_or(true)
}
