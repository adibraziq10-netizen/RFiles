use jni::objects::{JClass, JString};
use jni::sys::jstring;
use jni::JNIEnv;

struct Row<'a> {
    raw: &'a str,
    kind: &'a str,
    name: &'a str,
    folded: String,
}

#[no_mangle]
pub extern "system" fn Java_com_adib_rfiles_RustCore_filterAndSort(
    mut env: JNIEnv,
    _class: JClass,
    entries: JString,
    query: JString,
) -> jstring {
    let input: String = match env.get_string(&entries) {
        Ok(value) => value.into(),
        Err(_) => return std::ptr::null_mut(),
    };
    let needle: String = match env.get_string(&query) {
        Ok(value) => value.into(),
        Err(_) => return std::ptr::null_mut(),
    };

    let needle = needle.trim().to_lowercase();
    let mut rows: Vec<Row<'_>> = input
        .lines()
        .filter_map(|raw| {
            let mut fields = raw.splitn(4, '\t');
            let kind = fields.next()?;
            let name = fields.next()?;
            let folded = name.to_lowercase();
            if !needle.is_empty() && !folded.contains(&needle) {
                return None;
            }
            Some(Row { raw, kind, name, folded })
        })
        .collect();

    rows.sort_unstable_by(|a, b| {
        b.kind.cmp(a.kind)
            .then_with(|| a.folded.cmp(&b.folded))
            .then_with(|| a.name.cmp(b.name))
    });

    let output = rows.into_iter().map(|row| row.raw).collect::<Vec<_>>().join("\n");
    match env.new_string(output) {
        Ok(value) => value.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}
