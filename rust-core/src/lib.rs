use jni::objects::{JClass, JString};
use jni::sys::jstring;
use jni::JNIEnv;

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

    let needle = needle.to_lowercase();
    let mut rows: Vec<&str> = input
        .lines()
        .filter(|line| {
            let mut fields = line.splitn(4, '\t');
            let _kind = fields.next();
            fields.next().map(|name| name.to_lowercase().contains(&needle)).unwrap_or(false)
        })
        .collect();

    rows.sort_unstable_by(|a, b| {
        let mut left = a.splitn(4, '\t');
        let mut right = b.splitn(4, '\t');
        let left_kind = left.next().unwrap_or("0");
        let right_kind = right.next().unwrap_or("0");
        let left_name = left.next().unwrap_or("");
        let right_name = right.next().unwrap_or("");
        right_kind.cmp(left_kind).then_with(|| left_name.to_lowercase().cmp(&right_name.to_lowercase()))
    });

    let output = rows.join("\n");
    match env.new_string(output) {
        Ok(value) => value.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}
