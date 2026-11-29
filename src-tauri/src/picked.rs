//! A file the user chose in an open or save dialog.
//!
//! On desktop that is a path. Android's dialogs hand out `content://` URIs (the
//! system picker, Downloads, Drive…), which can't be opened as paths: there the
//! file is opened through the app's ContentResolver (`openFileDescriptor`) and its
//! name comes from the provider (`_display_name`). Everything else (size limits,
//! reading, writing) is the same on both.

use std::fs::File;
use std::io::{self, Read, Write};
use std::path::PathBuf;

use tauri_plugin_dialog::FilePath;

#[derive(Debug, Clone)]
pub enum Picked {
    Path(PathBuf),
    /// A `content://` (or other provider) URI on Android.
    #[cfg_attr(not(target_os = "android"), allow(dead_code))]
    Uri(String),
}

impl Picked {
    pub fn from_dialog(file: FilePath) -> Option<Self> {
        match file {
            FilePath::Path(p) => Some(Self::Path(p)),
            FilePath::Url(url) => match url.to_file_path() {
                Ok(p) => Some(Self::Path(p)),
                Err(()) if cfg!(target_os = "android") => Some(Self::Uri(url.to_string())),
                Err(()) => None,
            },
        }
    }

    /// The file's name as the user sees it ("attachment" when unknown).
    pub fn name(&self) -> String {
        let name = match self {
            Self::Path(p) => p.file_name().map(|n| n.to_string_lossy().into_owned()),
            Self::Uri(uri) => uri_name(uri),
        };
        name.filter(|n| !n.trim().is_empty())
            .unwrap_or_else(|| "attachment".into())
    }

    /// For messages: the path, or the name for a URI.
    pub fn display(&self) -> String {
        match self {
            Self::Path(p) => p.display().to_string(),
            Self::Uri(_) => self.name(),
        }
    }

    /// The local path, when there is one (desktop).
    pub fn path(&self) -> Option<&std::path::Path> {
        match self {
            Self::Path(p) => Some(p),
            Self::Uri(_) => None,
        }
    }

    pub fn open(&self) -> io::Result<File> {
        match self {
            Self::Path(p) => File::open(p),
            Self::Uri(uri) => open_uri(uri, "r"),
        }
    }

    /// Created or truncated, for writing.
    pub fn create(&self) -> io::Result<File> {
        match self {
            Self::Path(p) => File::create(p),
            Self::Uri(uri) => open_uri(uri, "wt"),
        }
    }

    pub fn read(&self) -> io::Result<Vec<u8>> {
        let mut data = Vec::new();
        self.open()?.read_to_end(&mut data)?;
        Ok(data)
    }

    /// The contents, or None when larger than `max` bytes (not read then).
    pub fn read_max(&self, max: u64) -> io::Result<Option<Vec<u8>>> {
        let file = self.open()?;
        if file.metadata().is_ok_and(|m| m.is_file() && m.len() > max) {
            return Ok(None);
        }
        // Providers may not report a size: stop reading past the limit.
        let mut data = Vec::new();
        file.take(max + 1).read_to_end(&mut data)?;
        Ok((data.len() as u64 <= max).then_some(data))
    }

    /// A save that failed: remove what the dialog left. Android's save screen
    /// creates the (empty) document itself; desktop dialogs create nothing.
    pub fn discard(&self) {
        if let Self::Uri(uri) = self {
            delete_uri(uri);
        }
    }

    pub fn write(&self, data: impl AsRef<[u8]>) -> io::Result<()> {
        let mut file = self.create()?;
        file.write_all(data.as_ref())?;
        file.sync_all().or(Ok(()))
    }
}

/// Every usable file of a multi-file dialog (None: cancelled).
pub fn all(files: Option<Vec<FilePath>>) -> Vec<Picked> {
    files
        .unwrap_or_default()
        .into_iter()
        .filter_map(Picked::from_dialog)
        .collect()
}

#[cfg(not(target_os = "android"))]
fn open_uri(_uri: &str, _mode: &str) -> io::Result<File> {
    Err(io::Error::new(
        io::ErrorKind::Unsupported,
        "not a local file",
    ))
}

#[cfg(not(target_os = "android"))]
fn uri_name(_uri: &str) -> Option<String> {
    None
}

#[cfg(not(target_os = "android"))]
fn delete_uri(_uri: &str) {}

#[cfg(target_os = "android")]
use android::{delete_uri, open_uri, uri_name};

#[cfg(target_os = "android")]
#[allow(unsafe_code)] // JNI handles from ndk-context; a file descriptor from Android
mod android {
    use std::fs::File;
    use std::io;
    use std::os::fd::FromRawFd;

    use jni::objects::{JObject, JString};
    use jni::{Env, JValue, jni_sig, jni_str};

    /// Call into Java with the application context; a Java exception becomes an
    /// io::Error (and is cleared, so the thread stays usable).
    fn with_env<T>(f: impl FnOnce(&mut Env, &JObject) -> jni::errors::Result<T>) -> io::Result<T> {
        let ctx = ndk_context::android_context();
        // SAFETY: Tauri initialised ndk-context with this process's VM and
        // application context; both stay valid for the life of the process.
        let vm = unsafe { jni::JavaVM::from_raw(ctx.vm().cast()) };
        vm.attach_current_thread(|env| -> jni::errors::Result<T> {
            // SAFETY: a valid global reference to the application context.
            let context = unsafe { JObject::from_raw(env, ctx.context().cast()) };
            let result = f(env, &context);
            if env.exception_check() {
                env.exception_clear();
            }
            result
        })
        .map_err(|e| io::Error::other(format!("Android: {e}")))
    }

    fn resolver<'l>(env: &mut Env<'l>, context: &JObject) -> jni::errors::Result<JObject<'l>> {
        env.call_method(
            context,
            jni_str!("getContentResolver"),
            jni_sig!("()Landroid/content/ContentResolver;"),
            &[],
        )?
        .l()
    }

    fn parse<'l>(env: &mut Env<'l>, uri: &str) -> jni::errors::Result<JObject<'l>> {
        let s = env.new_string(uri)?;
        env.call_static_method(
            jni_str!("android/net/Uri"),
            jni_str!("parse"),
            jni_sig!("(Ljava/lang/String;)Landroid/net/Uri;"),
            &[JValue::Object(&s)],
        )?
        .l()
    }

    /// `mode`: "r" to read, "wt" to write (truncate).
    pub fn open_uri(uri: &str, mode: &str) -> io::Result<File> {
        let fd = with_env(|env, context| {
            let resolver = resolver(env, context)?;
            let uri = parse(env, uri)?;
            let mode = env.new_string(mode)?;
            let pfd = env
                .call_method(
                    &resolver,
                    jni_str!("openFileDescriptor"),
                    jni_sig!(
                        "(Landroid/net/Uri;Ljava/lang/String;)Landroid/os/ParcelFileDescriptor;"
                    ),
                    &[JValue::Object(&uri), JValue::Object(&mode)],
                )?
                .l()?;
            if pfd.is_null() {
                return Ok(-1);
            }
            // The descriptor becomes ours; the ParcelFileDescriptor lets go of it.
            env.call_method(&pfd, jni_str!("detachFd"), jni_sig!("()I"), &[])?
                .i()
        })?;
        if fd < 0 {
            return Err(io::Error::new(
                io::ErrorKind::NotFound,
                "the file can't be opened",
            ));
        }
        // SAFETY: detachFd handed over an open descriptor nobody else owns.
        Ok(unsafe { File::from_raw_fd(fd) })
    }

    /// `DocumentsContract.deleteDocument` (best effort).
    pub fn delete_uri(uri: &str) {
        let _ = with_env(|env, context| {
            let resolver = resolver(env, context)?;
            let uri = parse(env, uri)?;
            env.call_static_method(
                jni_str!("android/provider/DocumentsContract"),
                jni_str!("deleteDocument"),
                jni_sig!("(Landroid/content/ContentResolver;Landroid/net/Uri;)Z"),
                &[JValue::Object(&resolver), JValue::Object(&uri)],
            )?
            .z()
        });
    }

    /// The provider's display name (`OpenableColumns.DISPLAY_NAME`).
    pub fn uri_name(uri: &str) -> Option<String> {
        with_env(|env, context| {
            let resolver = resolver(env, context)?;
            let uri = parse(env, uri)?;
            let null = JObject::null();
            let cursor = env
                .call_method(
                    &resolver,
                    jni_str!("query"),
                    jni_sig!(
                        "(Landroid/net/Uri;[Ljava/lang/String;Ljava/lang/String;[Ljava/lang/String;Ljava/lang/String;)Landroid/database/Cursor;"
                    ),
                    &[
                        JValue::Object(&uri),
                        JValue::Object(&null),
                        JValue::Object(&null),
                        JValue::Object(&null),
                        JValue::Object(&null),
                    ],
                )?
                .l()?;
            if cursor.is_null() {
                return Ok(None);
            }
            let mut name = None;
            if env
                .call_method(&cursor, jni_str!("moveToFirst"), jni_sig!("()Z"), &[])?
                .z()?
            {
                let column = env.new_string("_display_name")?;
                let index = env
                    .call_method(
                        &cursor,
                        jni_str!("getColumnIndex"),
                        jni_sig!("(Ljava/lang/String;)I"),
                        &[JValue::Object(&column)],
                    )?
                    .i()?;
                if index >= 0 {
                    let value = env
                        .call_method(
                            &cursor,
                            jni_str!("getString"),
                            jni_sig!("(I)Ljava/lang/String;"),
                            &[JValue::Int(index)],
                        )?
                        .l()?;
                    if !value.is_null() {
                        let value = env.cast_local::<JString>(value)?;
                        name = Some(value.try_to_string(env)?);
                    }
                }
            }
            env.call_method(&cursor, jni_str!("close"), jni_sig!("()V"), &[])?;
            Ok(name)
        })
        .ok()
        .flatten()
    }
}
