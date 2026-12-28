use jni::objects::{JClass, JString};
use jni::sys::jstring;
use jni::JNIEnv;

struct Row<'a> {
    raw: &'a str,
    kind: &'a str,
    name: &'a str,
    folded: String,
    rank: u8,
}

fn filter_and_sort(input: &str, needle: &str) -> String {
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
            let rank = if needle.is_empty() || folded == needle {
                0
            } else if folded.starts_with(&needle) {
                1
            } else if folded
                .split(|ch: char| !ch.is_alphanumeric())
                .any(|word| word.starts_with(&needle))
            {
                2
            } else {
                3
            };
            Some(Row {
                raw,
                kind,
                name,
                folded,
                rank,
            })
        })
        .collect();

    rows.sort_unstable_by(|a, b| {
        a.rank
            .cmp(&b.rank)
            .then_with(|| b.kind.cmp(a.kind))
            .then_with(|| a.folded.cmp(&b.folded))
            .then_with(|| a.name.cmp(b.name))
    });
    rows.into_iter()
        .map(|row| row.raw)
        .collect::<Vec<_>>()
        .join("\n")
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
    match env.new_string(filter_and_sort(&input, &needle)) {
        Ok(value) => value.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

#[cfg(test)]
mod tests {
    use super::filter_and_sort;

    #[test]
    fn filters_case_insensitively_and_ranks_exact_match_first() {
        let input = "0\tDocuments\t0\t0\n1\tdocument.txt\t1\t12\n1\tmy_document.txt\t2\t12\n1\tDOCUMENT\t3\t12";
        let output = filter_and_sort(input, "DOCUMENT");
        let lines: Vec<&str> = output.lines().collect();
        assert_eq!(lines.len(), 4);
        assert_eq!(lines[0], "1\tDOCUMENT\t3\t12");
    }

    #[test]
    fn empty_query_keeps_all_rows_and_sorts_directories_first() {
        let input = "1\tz.txt\t0\t1\n0\tFolder\t1\t0\n1\ta.txt\t2\t1";
        let output = filter_and_sort(input, "");
        let lines: Vec<&str> = output.lines().collect();
        assert_eq!(lines.len(), 3);
        assert_eq!(lines[0], "0\tFolder\t1\t0");
        assert_eq!(lines[1], "1\ta.txt\t2\t1");
    }

    #[test]
    fn no_match_returns_empty_output() {
        assert!(filter_and_sort("1\tphoto.jpg\t0\t1", "video").is_empty());
    }

    #[test]
    fn malformed_rows_are_ignored() {
        assert!(filter_and_sort("malformed\n\t\n", "x").is_empty());
    }
}
