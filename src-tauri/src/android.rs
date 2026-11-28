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
