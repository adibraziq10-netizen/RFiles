use jni::objects::{JClass, JString};
use jni::sys::jstring;
use jni::JNIEnv;
use std::fs;
use std::path::{Path, PathBuf};
use std::time::UNIX_EPOCH;

struct Row<'a> {
    raw: &'a str,
    kind: &'a str,
    name: &'a str,
    folded: String,
    rank: u8,
}

fn clean_field(value: &str) -> String {
    value.replace('\\t', " ").replace('\\r', " ").replace('\\n', " ")
}

fn file_row(path: &Path, metadata: &fs::Metadata) -> String {
    let name = path.file_name().and_then(|v| v.to_str()).unwrap_or("").to_owned();
    let kind = if metadata.is_dir() { "0" } else { "1" };
    let size = if metadata.is_file() { metadata.len() } else { 0 };
    let modified = metadata.modified().ok()
        .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
        .map(|d| d.as_millis().min(u64::MAX as u128) as u64)
        .unwrap_or(0);
    format!("{}\\t{}\\t{}\\t{}\\t{}", kind, clean_field(&name), size, modified, clean_field(&path.to_string_lossy()))
}

fn list_directory(path: &str) -> String {
    let dir = Path::new(path);
    let Ok(entries) = fs::read_dir(dir) else { return String::new(); };
    let mut rows: Vec<(bool, String, String)> = entries
        .filter_map(Result::ok)
        .filter_map(|entry| {
            let path = entry.path();
            let metadata = fs::symlink_metadata(&path).ok()?;
            let row = file_row(&path, &metadata);
            Some((metadata.is_dir(), entry.file_name().to_string_lossy().to_lowercase(), row))
        })
        .collect();
    rows.sort_unstable_by(|a, b| b.0.cmp(&a.0).then_with(|| a.1.cmp(&b.1)));
    rows.into_iter().map(|(_, _, row)| row).collect::<Vec<_>>().join("\\n")
}

fn scan_tree(path: &str, max_entries: usize) -> String {
    let root = PathBuf::from(path);
    let mut pending = vec![root];
    let mut visited = std::collections::HashSet::new();
    let mut rows = Vec::new();
    while let Some(folder) = pending.pop() {
        if rows.len() >= max_entries { break; }
        let canonical = folder.canonicalize().unwrap_or_else(|_| folder.clone());
        if !visited.insert(canonical) { continue; }
        let Ok(entries) = fs::read_dir(&folder) else { continue; };
        for entry in entries.filter_map(Result::ok) {
            if rows.len() >= max_entries { break; }
            let path = entry.path();
            let Ok(metadata) = fs::symlink_metadata(&path) else { continue; };
            // Do not recurse through symlinks: this prevents cycles and escaping the selected tree.
            if metadata.is_dir() && !metadata.file_type().is_symlink() {
                pending.push(path.clone());
            }
            rows.push(file_row(&path, &metadata));
        }
    }
    rows.join("\\n")
}

fn filter_and_sort(input: &str, needle: &str) -> String {
    let needle = needle.trim().to_lowercase();
    let mut rows: Vec<Row<'_>> = input.lines().filter_map(|raw| {
        let mut fields = raw.splitn(4, '\\t');
        let kind = fields.next()?;
        let name = fields.next()?;
        let folded = name.to_lowercase();
        if !needle.is_empty() && !folded.contains(&needle) { return None; }
        let rank = if needle.is_empty() || folded == needle { 0 }
            else if folded.starts_with(&needle) { 1 }
            else if folded.split(|ch: char| !ch.is_alphanumeric()).any(|word| word.starts_with(&needle)) { 2 }
            else { 3 };
        Some(Row { raw, kind, name, folded, rank })
    }).collect();
    rows.sort_unstable_by(|a, b| a.rank.cmp(&b.rank)
        .then_with(|| b.kind.cmp(a.kind))
        .then_with(|| a.folded.cmp(&b.folded))
        .then_with(|| a.name.cmp(b.name)));
    rows.into_iter().map(|row| row.raw).collect::<Vec<_>>().join("\\n")
}

fn read_string(env: &mut JNIEnv, value: &JString) -> Option<String> {
    env.get_string(value).ok().map(Into::into)
}

fn to_jstring(env: &mut JNIEnv, value: String) -> jstring {
    env.new_string(value).map(|s| s.into_raw()).unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_adib_rfiles_RustCore_filterAndSort(
    mut env: JNIEnv, _class: JClass, entries: JString, query: JString,
) -> jstring {
    let Some(input) = read_string(&mut env, &entries) else { return std::ptr::null_mut(); };
    let Some(needle) = read_string(&mut env, &query) else { return std::ptr::null_mut(); };
    to_jstring(&mut env, filter_and_sort(&input, &needle))
}

#[no_mangle]
pub extern "system" fn Java_com_adib_rfiles_RustCore_listDirectory(
    mut env: JNIEnv, _class: JClass, path: JString,
) -> jstring {
    let Some(path) = read_string(&mut env, &path) else { return std::ptr::null_mut(); };
    to_jstring(&mut env, list_directory(&path))
}

#[no_mangle]
pub extern "system" fn Java_com_adib_rfiles_RustCore_scanTree(
    mut env: JNIEnv, _class: JClass, path: JString, limit: jni::sys::jint,
) -> jstring {
    let Some(path) = read_string(&mut env, &path) else { return std::ptr::null_mut(); };
    let limit = usize::try_from(limit.max(1)).unwrap_or(50_000).min(250_000);
    to_jstring(&mut env, scan_tree(&path, limit))
}

#[cfg(test)]
mod tests {
    use super::{filter_and_sort, list_directory, scan_tree};
    use std::fs;
    use std::time::{SystemTime, UNIX_EPOCH};

    fn temp_dir() -> std::path::PathBuf {
        let id = SystemTime::now().duration_since(UNIX_EPOCH).unwrap().as_nanos();
        let path = std::env::temp_dir().join(format!("rfiles-test-{id}"));
        fs::create_dir_all(&path).unwrap();
        path
    }

    #[test]
    fn filters_case_insensitively_and_ranks_exact_match_first() {
        let input = "0\\tDocuments\\t0\\t0\\n1\\tdocument.txt\\t1\\t12\\n1\\tmy_document.txt\\t2\\t12\\n1\\tDOCUMENT\\t3\\t12";
        let output = filter_and_sort(input, "DOCUMENT");
        let lines: Vec<&str> = output.lines().collect();
        assert_eq!(lines.len(), 4);
        assert_eq!(lines[0], "1\\tDOCUMENT\\t3\\t12");
    }

    #[test]
    fn empty_query_keeps_all_rows_and_sorts_directories_first() {
        let input = "1\\tz.txt\\t0\\t1\\n0\\tFolder\\t1\\t0\\n1\\ta.txt\\t2\\t1";
        let output = filter_and_sort(input, "");
        let lines: Vec<&str> = output.lines().collect();
        assert_eq!(lines.len(), 3);
        assert_eq!(lines[0], "0\\tFolder\\t1\\t0");
        assert_eq!(lines[1], "1\\ta.txt\\t2\\t1");
    }

    #[test]
    fn no_match_returns_empty_output() { assert!(filter_and_sort("1\\tphoto.jpg\\t0\\t1", "video").is_empty()); }

    #[test]
    fn malformed_rows_are_ignored() { assert!(filter_and_sort("malformed\\n\\t\\n", "x").is_empty()); }

    #[test]
    fn lists_files_and_scans_nested_directories() {
        let root = temp_dir();
        fs::create_dir(root.join("nested")).unwrap();
        fs::write(root.join("hello.txt"), b"hello").unwrap();
        fs::write(root.join("nested").join("inside.txt"), b"inside").unwrap();
        let listed = list_directory(root.to_str().unwrap());
        assert!(listed.contains("hello.txt"));
        let scanned = scan_tree(root.to_str().unwrap(), 100);
        assert!(scanned.contains("inside.txt"));
        assert!(scanned.contains("hello.txt"));
        fs::remove_dir_all(root).unwrap();
    }
}
