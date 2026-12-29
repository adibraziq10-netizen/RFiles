use jni::objects::{JClass, JString};
use jni::sys::jstring;
use jni::JNIEnv;
use std::fs;
use std::path::{Path, PathBuf};
use std::time::UNIX_EPOCH;

#[derive(serde::Serialize, serde::Deserialize)]
struct FileRecord {
    name: String,
    path: String,
    is_directory: bool,
    size: u64,
    modified_ms: u64,
}

#[derive(serde::Serialize, serde::Deserialize)]
struct Listing {
    entries: Vec<FileRecord>,
    truncated: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    error: Option<String>,
}

fn encode_listing(entries: Vec<FileRecord>, truncated: bool, error: Option<String>) -> String {
    serde_json::to_string(&Listing { entries, truncated, error })
        .unwrap_or_else(|_| r#"{"entries":[],"truncated":false,"error":"Unable to encode file listing"}"#.to_owned())
}

fn file_record(path: &Path, metadata: &fs::Metadata) -> FileRecord {
    let name = path
        .file_name()
        .map(|value| value.to_string_lossy().into_owned())
        .unwrap_or_default();
    let modified_ms = metadata.modified().ok()
        .and_then(|time| time.duration_since(UNIX_EPOCH).ok())
        .map(|duration| duration.as_millis().min(u64::MAX as u128) as u64)
        .unwrap_or(0);
    FileRecord {
        name,
        path: path.to_string_lossy().into_owned(),
        is_directory: metadata.is_dir() && !metadata.file_type().is_symlink(),
        size: if metadata.is_file() { metadata.len() } else { 0 },
        modified_ms,
    }
}

fn list_directory(path: &str) -> String {
    let directory = Path::new(path);
    let iterator = match fs::read_dir(directory) {
        Ok(iterator) => iterator,
        Err(error) => return encode_listing(Vec::new(), false, Some(error.to_string())),
    };
    let mut rows = Vec::new();
    for item in iterator {
        let Ok(item) = item else { continue };
        let path = item.path();
        let Ok(metadata) = fs::symlink_metadata(&path) else { continue };
        rows.push(file_record(&path, &metadata));
    }
    rows.sort_by_cached_key(|entry| (!entry.is_directory, entry.name.to_lowercase()));
    encode_listing(rows, false, None)
}

fn scan_tree(path: &str, max_entries: usize) -> String {
    let root = PathBuf::from(path);
    match fs::symlink_metadata(&root) {
        Ok(metadata) if metadata.is_dir() && !metadata.file_type().is_symlink() => {}
        Ok(_) => {
            return encode_listing(Vec::new(), false, Some("Search root is not a regular directory".to_owned()));
        }
        Err(error) => return encode_listing(Vec::new(), false, Some(error.to_string())),
    }
    let mut pending = vec![root];
    let mut rows = Vec::new();
    let mut truncated = false;

    while let Some(folder) = pending.pop() {
        if rows.len() >= max_entries {
            truncated = true;
            break;
        }
        let Ok(iterator) = fs::read_dir(&folder) else { continue };
        for item in iterator {
            if rows.len() >= max_entries {
                truncated = true;
                break;
            }
            let Ok(item) = item else { continue };
            let path = item.path();
            let Ok(metadata) = fs::symlink_metadata(&path) else { continue };
            // Never recurse through symbolic links.
            if metadata.is_dir() && !metadata.file_type().is_symlink() {
                pending.push(path.clone());
            }
            rows.push(file_record(&path, &metadata));
        }
        if truncated {
            break;
        }
    }
    encode_listing(rows, truncated, None)
}

fn read_string(env: &mut JNIEnv, value: &JString) -> Option<String> {
    env.get_string(value).ok().map(Into::into)
}

fn to_jstring(env: &mut JNIEnv, value: String) -> jstring {
    env.new_string(value).map(|s| s.into_raw()).unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_adib_rfiles_RustCore_listDirectory(
    mut env: JNIEnv,
    _class: JClass,
    path: JString,
) -> jstring {
    let Some(path) = read_string(&mut env, &path) else {
        let error = encode_listing(Vec::new(), false, Some("Invalid JNI path string".to_owned()));
        return to_jstring(&mut env, error);
    };
    to_jstring(&mut env, list_directory(&path))
}

#[no_mangle]
pub extern "system" fn Java_com_adib_rfiles_RustCore_scanTree(
    mut env: JNIEnv,
    _class: JClass,
    path: JString,
    limit: jni::sys::jint,
) -> jstring {
    let Some(path) = read_string(&mut env, &path) else {
        let error = encode_listing(Vec::new(), false, Some("Invalid JNI path string".to_owned()));
        return to_jstring(&mut env, error);
    };
    let limit = usize::try_from(limit.max(1)).unwrap_or(50_000).min(250_000);
    to_jstring(&mut env, scan_tree(&path, limit))
}


fn path_entry_exists(path: &Path) -> bool {
    fs::symlink_metadata(path).is_ok()
}

fn validate_transfer_paths(source: &Path, destination: &Path) -> std::io::Result<()> {
    let source_metadata = fs::symlink_metadata(source)?;
    if source_metadata.file_type().is_symlink() {
        return Err(std::io::Error::new(
            std::io::ErrorKind::Unsupported,
            "symbolic links are not copied or moved",
        ));
    }
    if path_entry_exists(destination) {
        return Err(std::io::Error::new(
            std::io::ErrorKind::AlreadyExists,
            "destination already exists",
        ));
    }
    let source_absolute = source.canonicalize()?;
    let destination_name = destination.file_name().ok_or_else(|| {
        std::io::Error::new(std::io::ErrorKind::InvalidInput, "destination name is missing")
    })?;
    let destination_parent = destination.parent().unwrap_or_else(|| Path::new(".")).canonicalize()?;
    let destination_absolute = destination_parent.join(destination_name);
    if source_metadata.is_dir() && destination_absolute.starts_with(&source_absolute) {
        return Err(std::io::Error::new(
            std::io::ErrorKind::InvalidInput,
            "cannot copy or move a folder into itself",
        ));
    }
    Ok(())
}

fn copy_recursive(source: &Path, destination: &Path) -> std::io::Result<()> {
    if path_entry_exists(destination) {
        return Err(std::io::Error::new(std::io::ErrorKind::AlreadyExists, "destination already exists"));
    }
    let metadata = fs::symlink_metadata(source)?;
    if metadata.file_type().is_symlink() {
        return Err(std::io::Error::new(
            std::io::ErrorKind::Unsupported,
            "symbolic links are not copied",
        ));
    }

    if metadata.is_dir() {
        // create_dir is intentional: it atomically fails if another item appears here.
        fs::create_dir(destination)?;
        let result = (|| {
            for entry in fs::read_dir(source)? {
                let entry = entry?;
                copy_recursive(&entry.path(), &destination.join(entry.file_name()))?;
            }
            // Best-effort: Android external storage (FUSE/sdcardfs) often rejects chmod.
            let _ = fs::set_permissions(destination, metadata.permissions());
            Ok(())
        })();
        if result.is_err() {
            let _ = fs::remove_dir_all(destination);
        }
        result
    } else if metadata.is_file() {
        if let Some(parent) = destination.parent() { fs::create_dir_all(parent)?; }
        let mut created_destination = false;
        let result = (|| {
            let mut input = fs::File::open(source)?;
            let mut output = fs::OpenOptions::new().write(true).create_new(true).open(destination)?;
            created_destination = true;
            std::io::copy(&mut input, &mut output)?;
            Ok(())
        })();
        if result.is_err() && created_destination {
            let _ = fs::remove_file(destination);
        }
        result
    } else {
        Err(std::io::Error::new(
            std::io::ErrorKind::Unsupported,
            "unsupported filesystem entry type",
        ))
    }
}

fn operation_result(result: std::io::Result<()>) -> String {
    match result {
        Ok(()) => "OK".to_owned(),
        Err(error) => format!("ERROR:{}", error),
    }
}

fn create_directory(path: &str) -> String {
    operation_result(fs::create_dir(Path::new(path)))
}
fn create_file(path: &str) -> String {
    operation_result(fs::OpenOptions::new().write(true).create_new(true).open(Path::new(path)).map(|_| ()))
}
const MAX_TEXT_BYTES: u64 = 2 * 1024 * 1024;
static TEMP_COUNTER: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);

fn read_text(path: &str) -> String {
    use std::io::Read;
    let path = Path::new(path);
    match fs::symlink_metadata(path) {
        Ok(metadata) if metadata.is_file() && !metadata.file_type().is_symlink() => {
            if metadata.len() > MAX_TEXT_BYTES {
                return "ERROR:File teks terlalu besar. Batas editor 2 MB.".to_owned();
            }
        }
        Ok(_) => return "ERROR:only regular files can be read".to_owned(),
        Err(error) => return format!("ERROR:{}", error),
    }
    let file = match fs::File::open(path) {
        Ok(file) => file,
        Err(error) => return format!("ERROR:{}", error),
    };
    let mut bytes = Vec::new();
    if let Err(error) = file.take(MAX_TEXT_BYTES + 1).read_to_end(&mut bytes) {
        return format!("ERROR:{}", error);
    }
    if bytes.len() as u64 > MAX_TEXT_BYTES {
        return "ERROR:File teks terlalu besar. Batas editor 2 MB.".to_owned();
    }
    match String::from_utf8(bytes) {
        Ok(value) => format!("OK\n{}", value),
        Err(error) => format!("ERROR:{}", error),
    }
}

fn write_text(path: &str, content: &str) -> String {
    let path = Path::new(path);
    let existing_permissions = match fs::symlink_metadata(path) {
        Ok(metadata) if metadata.is_file() && !metadata.file_type().is_symlink() => {
            Some(metadata.permissions())
        }
        Ok(_) => return "ERROR:only regular files can be written".to_owned(),
        Err(error) => return format!("ERROR:{}", error),
    };
    operation_result(write_atomic(
        path,
        content.as_bytes(),
        existing_permissions,
    ))
}

/// Writes a synced temp file beside the target, then renames it over the target.
fn write_atomic(
    path: &Path,
    content: &[u8],
    existing_permissions: Option<fs::Permissions>,
) -> std::io::Result<()> {
    use std::io::Write;
    let stamp = std::time::SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_nanos())
        .unwrap_or(0);
    let pid = std::process::id();
    let seq = TEMP_COUNTER.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
    let temp = path.with_file_name(format!(".rfiles-{pid}-{stamp}-{seq}.tmp"));
    let mut file = fs::OpenOptions::new()
        .write(true)
        .create_new(true)
        .open(&temp)?;
    let result = file.write_all(content).and_then(|()| {
        if let Some(permissions) = existing_permissions {
            // Best-effort: Android external storage may disallow chmod.
            let _ = fs::set_permissions(&temp, permissions);
        }
        file.sync_all()
    });
    drop(file);
    let result = result.and_then(|()| fs::rename(&temp, path));
    if result.is_err() {
        let _ = fs::remove_file(&temp);
    }
    result
}

fn is_same_entry(source: &Path, destination: &Path) -> bool {
    #[cfg(unix)]
    {
        use std::os::unix::fs::MetadataExt;
        if let (Ok(src_meta), Ok(dst_meta)) =
            (fs::symlink_metadata(source), fs::symlink_metadata(destination))
        {
            return src_meta.dev() == dst_meta.dev() && src_meta.ino() == dst_meta.ino();
        }
        false
    }
    #[cfg(not(unix))]
    {
        let _ = (source, destination);
        false
    }
}

fn rename_path(source: &str, destination: &str) -> String {
    let source = Path::new(source);
    let destination = Path::new(destination);
    if !path_entry_exists(source) {
        return "ERROR:source does not exist".to_owned();
    }
    if source == destination {
        return "OK".to_owned();
    }
    if path_entry_exists(destination) && !is_same_entry(source, destination) {
        return "ERROR:destination already exists".to_owned();
    }
    operation_result(fs::rename(source, destination))
}
fn delete_path(path: &str) -> String {
    let path = Path::new(path);
    let result = fs::symlink_metadata(path).and_then(|metadata| {
        if metadata.is_dir() && !metadata.file_type().is_symlink() {
            fs::remove_dir_all(path)
        } else {
            fs::remove_file(path)
        }
    });
    operation_result(result)
}
fn copy_path(source: &str, destination: &str) -> String {
    let source = Path::new(source);
    let destination = Path::new(destination);
    let result = validate_transfer_paths(source, destination)
        .and_then(|()| copy_recursive(source, destination));
    operation_result(result)
}
fn move_path(source: &str, destination: &str) -> String {
    let source_path = Path::new(source);
    let destination_path = Path::new(destination);
    if let Err(error) = validate_transfer_paths(source_path, destination_path) {
        return format!("ERROR:{}", error);
    }
    match fs::rename(source_path, destination_path) {
        Ok(()) => "OK".to_owned(),
        Err(rename_error) => match copy_recursive(source_path, destination_path) {
            Ok(()) => match fs::symlink_metadata(source_path).and_then(|m| {
                if m.is_dir() && !m.file_type().is_symlink() { fs::remove_dir_all(source_path) } else { fs::remove_file(source_path) }
            }) {
                Ok(()) => "OK".to_owned(),
                Err(error) => format!("ERROR:copied but source cleanup failed: {}", error),
            },
            Err(copy_error) => format!("ERROR:move failed ({}); copy failed ({})", rename_error, copy_error),
        },
    }
}

#[no_mangle]
pub extern "system" fn Java_com_adib_rfiles_RustCore_createDirectory(
    mut env: JNIEnv,
    _class: JClass,
    path: JString,
) -> jstring {
    let Some(path) = read_string(&mut env, &path) else {
        return to_jstring(&mut env, "ERROR:invalid JNI string".to_owned());
    };
    to_jstring(&mut env, create_directory(&path))
}
#[no_mangle]
pub extern "system" fn Java_com_adib_rfiles_RustCore_createFile(
    mut env: JNIEnv,
    _class: JClass,
    path: JString,
) -> jstring {
    let Some(path) = read_string(&mut env, &path) else {
        return to_jstring(&mut env, "ERROR:invalid JNI string".to_owned());
    };
    to_jstring(&mut env, create_file(&path))
}
#[no_mangle]
pub extern "system" fn Java_com_adib_rfiles_RustCore_readText(
    mut env: JNIEnv,
    _class: JClass,
    path: JString,
) -> jstring {
    let Some(path) = read_string(&mut env, &path) else {
        return to_jstring(&mut env, "ERROR:invalid JNI string".to_owned());
    };
    to_jstring(&mut env, read_text(&path))
}
#[no_mangle]
pub extern "system" fn Java_com_adib_rfiles_RustCore_writeText(
    mut env: JNIEnv,
    _class: JClass,
    path: JString,
    content: JString,
) -> jstring {
    let Some(path) = read_string(&mut env, &path) else {
        return to_jstring(&mut env, "ERROR:invalid JNI string".to_owned());
    };
    let Some(content) = read_string(&mut env, &content) else {
        return to_jstring(&mut env, "ERROR:invalid JNI string".to_owned());
    };
    to_jstring(&mut env, write_text(&path, &content))
}
#[no_mangle]
pub extern "system" fn Java_com_adib_rfiles_RustCore_renamePath(
    mut env: JNIEnv,
    _class: JClass,
    source: JString,
    destination: JString,
) -> jstring {
    let (Some(source), Some(destination)) = (
        read_string(&mut env, &source),
        read_string(&mut env, &destination),
    ) else {
        return to_jstring(&mut env, "ERROR:invalid JNI string".to_owned());
    };
    to_jstring(&mut env, rename_path(&source, &destination))
}
#[no_mangle]
pub extern "system" fn Java_com_adib_rfiles_RustCore_deletePath(
    mut env: JNIEnv,
    _class: JClass,
    path: JString,
) -> jstring {
    let Some(path) = read_string(&mut env, &path) else {
        return to_jstring(&mut env, "ERROR:invalid JNI string".to_owned());
    };
    to_jstring(&mut env, delete_path(&path))
}
#[no_mangle]
pub extern "system" fn Java_com_adib_rfiles_RustCore_copyPath(
    mut env: JNIEnv,
    _class: JClass,
    source: JString,
    destination: JString,
) -> jstring {
    let (Some(source), Some(destination)) = (
        read_string(&mut env, &source),
        read_string(&mut env, &destination),
    ) else {
        return to_jstring(&mut env, "ERROR:invalid JNI string".to_owned());
    };
    to_jstring(&mut env, copy_path(&source, &destination))
}
#[no_mangle]
pub extern "system" fn Java_com_adib_rfiles_RustCore_movePath(
    mut env: JNIEnv,
    _class: JClass,
    source: JString,
    destination: JString,
) -> jstring {
    let (Some(source), Some(destination)) = (
        read_string(&mut env, &source),
        read_string(&mut env, &destination),
    ) else {
        return to_jstring(&mut env, "ERROR:invalid JNI string".to_owned());
    };
    to_jstring(&mut env, move_path(&source, &destination))
}

#[cfg(test)]
mod tests {
    use super::{copy_path, create_directory, create_file, delete_path, list_directory, move_path, read_text, rename_path, scan_tree, write_text};
    use std::fs;
    use std::time::{SystemTime, UNIX_EPOCH};

    fn temp_dir() -> std::path::PathBuf {
        let id = SystemTime::now().duration_since(UNIX_EPOCH).unwrap().as_nanos();
        let path = std::env::temp_dir().join(format!("rfiles-test-{id}"));
        fs::create_dir_all(&path).unwrap();
        path
    }

    #[test]
    fn lists_files_and_scans_nested_directories() {
        let root = temp_dir();
        fs::create_dir(root.join("nested")).unwrap();
        fs::write(root.join("hello.txt"), b"hello").unwrap();
        fs::write(root.join("nested").join("inside.txt"), b"inside").unwrap();
        let listed = list_directory(root.to_str().unwrap());
        assert!(listed.contains("hello.txt"));
        assert!(!listed.contains("\"error\""));
        let scanned = scan_tree(root.to_str().unwrap(), 100);
        assert!(scanned.contains("inside.txt"));
        assert!(scanned.contains("hello.txt"));
        assert!(!scanned.contains("\"error\""));
        fs::remove_dir_all(root).unwrap();
    }
    #[test]
    fn json_listing_preserves_tabs_and_newlines_in_file_names() {
        let root = temp_dir();
        let unusual_name = "line\nbreak\tname.txt";
        fs::write(root.join(unusual_name), b"content").unwrap();
        let raw = list_directory(root.to_str().unwrap());
        let listing: super::Listing = serde_json::from_str(&raw).unwrap();
        assert!(listing.entries.iter().any(|entry| entry.name == unusual_name));
        assert!(listing.entries.iter().any(|entry| entry.path.ends_with(unusual_name)));
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn listing_reports_directory_errors_instead_of_looking_empty() {
        let root = temp_dir().join("missing");
        let raw = list_directory(root.to_str().unwrap());
        let listing: super::Listing = serde_json::from_str(&raw).unwrap();
        assert!(listing.entries.is_empty());
        assert!(listing.error.is_some());
    }

    #[cfg(unix)]
    #[test]
    fn recursive_copy_rejects_nested_symlinks_without_leaving_partial_output() {
        use std::os::unix::fs::symlink;
        let root = temp_dir();
        let outside = temp_dir();
        let source = root.join("source");
        let destination = root.join("destination");
        fs::create_dir(&source).unwrap();
        fs::write(outside.join("secret.txt"), b"outside").unwrap();
        symlink(outside.join("secret.txt"), source.join("linked.txt")).unwrap();
        let result = copy_path(source.to_str().unwrap(), destination.to_str().unwrap());
        assert!(result.starts_with("ERROR:"));
        assert!(!destination.exists());
        fs::remove_dir_all(root).unwrap();
        fs::remove_dir_all(outside).unwrap();
    }

    #[test]
    fn scan_tree_reports_when_result_limit_is_reached() {
        let root = temp_dir();
        for name in ["a.txt", "b.txt", "c.txt"] {
            fs::write(root.join(name), b"x").unwrap();
        }
        let raw = scan_tree(root.to_str().unwrap(), 2);
        let listing: super::Listing = serde_json::from_str(&raw).unwrap();
        assert_eq!(listing.entries.len(), 2);
        assert!(listing.truncated);
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn scan_tree_reports_missing_root_as_an_error() {
        let root = temp_dir().join("does-not-exist");
        let raw = scan_tree(root.to_str().unwrap(), 10);
        let listing: super::Listing = serde_json::from_str(&raw).unwrap();
        assert!(listing.entries.is_empty());
        assert!(listing.error.is_some());
    }

    #[cfg(unix)]
    #[test]
    fn copy_does_not_replace_a_dangling_destination_symlink() {
        use std::os::unix::fs::symlink;
        let root = temp_dir();
        let source = root.join("source.txt");
        let destination = root.join("destination.txt");
        fs::write(&source, b"safe").unwrap();
        symlink(root.join("missing-target"), &destination).unwrap();
        let result = copy_path(source.to_str().unwrap(), destination.to_str().unwrap());
        assert!(result.starts_with("ERROR:"));
        assert!(fs::symlink_metadata(&destination).unwrap().file_type().is_symlink());
        fs::remove_dir_all(root).unwrap();
    }

    #[cfg(unix)]
    #[test]
    fn text_operations_reject_symbolic_links() {
        use std::os::unix::fs::symlink;
        let root = temp_dir();
        let target = root.join("target.txt");
        let link = root.join("link.txt");
        fs::write(&target, b"original").unwrap();
        symlink(&target, &link).unwrap();

        assert!(read_text(link.to_str().unwrap()).starts_with("ERROR:"));
        assert!(write_text(link.to_str().unwrap(), "changed").starts_with("ERROR:"));
        assert_eq!(fs::read_to_string(&target).unwrap(), "original");

        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn creates_edits_renames_copies_moves_and_deletes_files() {
        let root = temp_dir();
        let source = root.join("note.txt");
        let copied = root.join("copy.txt");
        let moved = root.join("moved.txt");
        assert_eq!(create_directory(root.join("folder").to_str().unwrap()), "OK");
        assert_eq!(create_file(source.to_str().unwrap()), "OK");
        assert_eq!(write_text(source.to_str().unwrap(), "RFiles note"), "OK");
        assert_eq!(read_text(source.to_str().unwrap()), "OK\nRFiles note");
        assert_eq!(rename_path(source.to_str().unwrap(), copied.to_str().unwrap()), "OK");
        assert_eq!(copy_path(copied.to_str().unwrap(), moved.to_str().unwrap()), "OK");
        assert_eq!(move_path(moved.to_str().unwrap(), root.join("folder/moved.txt").to_str().unwrap()), "OK");
        assert_eq!(delete_path(copied.to_str().unwrap()), "OK");
        assert!(!copied.exists());
        assert!(root.join("folder/moved.txt").exists());
        fs::remove_dir_all(root).unwrap();
    }

}

#[cfg(test)]
mod atomic_write_tests {
    use super::*;
    #[test]
    fn replaces_content_and_leaves_no_temp_file() {
        let folder = std::env::temp_dir().join(format!("rfiles-atomic-{}", std::process::id()));
        fs::create_dir_all(&folder).unwrap();
        let file = folder.join("a.txt");
        fs::write(&file, "lama").unwrap();
        assert_eq!(write_text(file.to_str().unwrap(), "baru"), "OK");
        assert_eq!(fs::read_to_string(&file).unwrap(), "baru");
        assert_eq!(fs::read_dir(&folder).unwrap().count(), 1);
        fs::remove_dir_all(folder).unwrap();
    }

    #[cfg(unix)]
    #[test]
    fn write_text_preserves_existing_file_permissions() {
        use std::os::unix::fs::PermissionsExt;
        let folder = std::env::temp_dir().join(format!("rfiles-perm-{}", std::process::id()));
        let _ = fs::remove_dir_all(&folder);
        fs::create_dir_all(&folder).unwrap();
        let file = folder.join("script.sh");
        fs::write(&file, "echo lama").unwrap();
        fs::set_permissions(&file, fs::Permissions::from_mode(0o750)).unwrap();
        assert_eq!(write_text(file.to_str().unwrap(), "echo baru"), "OK");
        let mode = fs::metadata(&file).unwrap().permissions().mode() & 0o777;
        assert_eq!(mode, 0o750);
        fs::remove_dir_all(folder).unwrap();
    }

    #[test]
    fn read_text_rejects_files_larger_than_editor_limit() {
        let folder = std::env::temp_dir().join(format!("rfiles-limit-{}", std::process::id()));
        let _ = fs::remove_dir_all(&folder);
        fs::create_dir_all(&folder).unwrap();
        let file = folder.join("big.txt");
        fs::write(&file, vec![b'a'; (MAX_TEXT_BYTES + 1) as usize]).unwrap();
        assert!(read_text(file.to_str().unwrap()).starts_with("ERROR:"));
        fs::remove_dir_all(folder).unwrap();
    }

    #[test]
    fn rename_path_handles_same_path_missing_source_and_existing_target() {
        let folder = std::env::temp_dir().join(format!("rfiles-rename-{}", std::process::id()));
        let _ = fs::remove_dir_all(&folder);
        fs::create_dir_all(&folder).unwrap();
        let a = folder.join("a.txt");
        let b = folder.join("b.txt");
        let missing = folder.join("missing.txt");
        fs::write(&a, "a").unwrap();
        fs::write(&b, "b").unwrap();

        assert!(rename_path(missing.to_str().unwrap(), folder.join("x.txt").to_str().unwrap())
            .starts_with("ERROR:"));
        assert_eq!(rename_path(a.to_str().unwrap(), a.to_str().unwrap()), "OK");
        assert!(rename_path(a.to_str().unwrap(), b.to_str().unwrap()).starts_with("ERROR:"));
        assert_eq!(fs::read_to_string(&b).unwrap(), "b");

        fs::remove_dir_all(folder).unwrap();
    }
}
