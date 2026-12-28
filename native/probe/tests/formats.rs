#[path = "formats/samples.rs"]
mod samples;
use dalapp_kernel::Error;
use dalapp_probe::formats::{inspect, render};
use samples::*;
use serde_json::{Value, json};

fn office_examples() -> [(&'static str, Value); 3] {
    [
        (
            "docx",
            json!({ "paragraphs": ["本周交付", "周一完成清点，周三完成核对。", "甲组\t12 件\n乙组\t8 件", "  记录 <A> & B  "] }),
        ),
        (
            "xlsx",
            json!({ "rows": [
            ["编号", "计划", "完成", "核对", "备注"],
            ["001", 14, 12.5, true, "=1+1"],
            ["002", 6, null, false, "甲 < 乙 & 丙"],
            ["003", -2, 2, true, "@合计"]
        ] }),
        ),
        (
            "pptx",
            json!({ "slides": [
            {"title": "本周完成两组清点", "body": "甲组完成 12 件，乙组完成 8 件。\n两组记录已核对。"},
            {"title": "下周复核交接记录", "body": "周一复查标记为 <A> & <B> 的记录。\n周三确认归档。"}
        ] }),
        ),
    ]
}

#[test]
fn office_reopens_actual_items_and_appends_without_changing_the_source() {
    for (kind, spec) in office_examples() {
        let source = render(kind, &spec, None).unwrap();
        let report = inspect(kind, &source).unwrap();
        assert_eq!(report["bytes"], source.len());
        assert_eq!(report["kind"], kind);
        assert_eq!(report["extension"], kind);
        let field = spec.as_object().unwrap().keys().next().unwrap();
        assert_eq!(report[field], spec[field]);
        let extra = json!({(field):[spec[field][0]]});
        let extended = render(kind, &extra, Some(&source)).unwrap();
        let mut expected = spec[field].as_array().unwrap().clone();
        expected.push(spec[field][0].clone());
        assert_eq!(
            inspect(kind, &extended).unwrap()[field],
            Value::Array(expected)
        );
        assert_eq!(inspect(kind, &source).unwrap(), report);
        assert_eq!(render(kind, &spec, None).unwrap(), source);
    }
}

#[test]
fn damaged_packages_and_wrong_types_cannot_be_inspected_or_extended() {
    for (kind, spec) in office_examples() {
        let original = render(kind, &spec, None).unwrap();
        let other = if kind == "docx" { "pptx" } else { "docx" };
        assert!(inspect(other, &original).is_err());
        assert!(inspect(kind, &original[..original.len() - 1]).is_err());
        for index in [0, 14, original.len() / 2, original.len() - 1] {
            let mut bytes = original.clone();
            bytes[index] ^= 1;
            assert!(matches!(inspect(kind, &bytes), Err(Error::Content)));
            assert!(matches!(
                render(kind, &spec, Some(&bytes)),
                Err(Error::Content)
            ));
        }
        let mut bytes = original;
        bytes.extend(b"extra");
        assert!(inspect(kind, &bytes).is_err());
    }
}

#[test]
fn content_stays_plain_text_even_when_it_looks_like_active_markup() {
    let cells = json!([
        "=SUM(A1:B1)",
        "+1+1",
        "-23",
        "@sum",
        "  =2",
        "</t></is></c><f>1+1</f>",
        "https://invalid.example/",
        "&lt;",
        "'\"<>"
    ]);
    let spec = json!({"rows":[cells]});
    let bytes = render("xlsx", &spec, None).unwrap();
    assert_eq!(inspect("xlsx", &bytes).unwrap()["rows"], spec["rows"]);
    // ZIP STORE makes these exact external OOXML protocol tokens visible. Safety
    // invariant: no active formula, hyperlink or outgoing OPC relationship.
    for token in ["<f>", "<f ", "<hyperlink", "TargetMode=\"External\""] {
        assert!(!bytes.windows(token.len()).any(|s| s == token.as_bytes()));
    }
    let spec = json!({"rows":[vec!["单元格"; 64]]});
    let bytes = render("xlsx", &spec, None).unwrap();
    assert_eq!(inspect("xlsx", &bytes).unwrap()["rows"], spec["rows"]);
}

#[test]
fn large_escaped_tables_stay_inspectable_after_reopen() {
    let mut rows = vec![vec![json!(-1.23456789012345e-120); 64]; 64];
    for cell in &mut rows[0][..4] {
        *cell = Value::String("\"".repeat(16 * 1024));
    }
    let spec = json!({"rows":rows});
    let bytes = render("xlsx", &spec, None).unwrap();
    let report = inspect("xlsx", &bytes).unwrap();
    assert_eq!(report["rows"], spec["rows"]);
    assert!(serde_json::to_vec(&report).unwrap().len() <= 256 * 1024);
    assert!(render("xlsx", &json!({"rows":[[1]]}), Some(&bytes)).is_err());
}

#[test]
fn invalid_values_limits_and_non_appendable_sources_fail_closed() {
    for (kind, spec) in [
        ("docx", json!({"paragraphs":[]})),
        ("docx", json!({"paragraphs":["bad\u{0000}"]})),
        ("docx", json!({"paragraphs":["ok"], "other":1})),
        ("docx", json!({"paragraphs":["x".repeat(32768)]})),
        ("docx", json!({"paragraphs":vec!["x".repeat(20000);7]})),
        ("xlsx", json!({"rows":[[{"formula":"1+1"}]]})),
        ("xlsx", json!({"rows":[[1_000_000_000_000_000_u64]]})),
        ("xlsx", json!({"rows":[[0.1234567890123456]]})),
        ("xlsx", json!({"rows":[[1e-310]]})),
        ("xlsx", json!({"rows":[vec![Value::Null;65]]})),
        ("xlsx", json!({"rows":vec![vec![1;64];129]})),
        ("pptx", json!({"slides":[{"title":"", "body":"a"}]})),
        (
            "pptx",
            json!({"slides":[{"title":"a", "body":"x\n".repeat(15)}]}),
        ),
        (
            "pptx",
            json!({"slides":[{"title":"a", "body":"a", "url":"x"}]}),
        ),
        (
            "pptx",
            json!({"slides":vec![json!({"title":"a", "body":"a"});65]}),
        ),
        ("unknown", json!({})),
    ] {
        assert!(matches!(render(kind, &spec, None), Err(Error::Invalid)));
    }
    let spec = json!({"paragraphs":vec!["段";1024]});
    let bytes = render("docx", &spec, None).unwrap();
    assert!(render("docx", &json!({"paragraphs":["超出"]}), Some(&bytes)).is_err());
    assert!(render("xlsx", &json!({"rows":[[1]]}), Some(&bytes)).is_err());
}

#[test]
fn media_requires_the_correct_kind_and_preserves_valid_bytes() {
    for (kind, bytes, mime) in [
        ("image", png_bytes(), "image/png"),
        ("audio", wave_bytes(), "audio/wav"),
        ("video", mp4_bytes(), "video/mp4"),
    ] {
        let info = inspect(kind, &bytes).unwrap();
        assert_eq!(info["mime"], mime);
        assert_eq!(info["bytes"], bytes.len());
        assert_eq!(render(kind, &json!({}), Some(&bytes)).unwrap(), bytes);
        assert!(render(kind, &json!({}), None).is_err());
        assert!(render(kind, &json!({"url":"x"}), Some(&bytes)).is_err());
        for other in ["image", "audio", "video"]
            .into_iter()
            .filter(|s| *s != kind)
        {
            assert!(inspect(other, &bytes).is_err());
            assert!(render(other, &json!({}), Some(&bytes)).is_err());
        }
        for n in 0..bytes.len() {
            assert!(inspect(kind, &bytes[..n]).is_err(), "{kind}: {n}");
        }
        let mut trailing = bytes;
        trailing.push(0);
        assert!(inspect(kind, &trailing).is_err());
    }
}

#[test]
fn image_uses_the_pixel_stream_not_just_the_png_signature() {
    let mut bytes = png_bytes();
    let info = inspect("image", &bytes).unwrap();
    assert_eq!(info["width"], 2);
    assert_eq!(info["height"], 1);
    let idat = bytes.windows(4).position(|s| s == b"IDAT").unwrap();
    let n = u32::from_be_bytes(bytes[idat - 4..idat].try_into().unwrap()) as usize;
    bytes[idat + 4] = 0;
    // Even with a recomputed chunk CRC the broken zlib stream must not pass.
    let end = idat + 4 + n;
    let crc = crc32fast::hash(&bytes[idat..end]);
    bytes[end..end + 4].copy_from_slice(&crc.to_be_bytes());
    assert!(inspect("image", &bytes).is_err());

    let mut oversize = png_bytes();
    oversize[16..20].copy_from_slice(&u32::MAX.to_be_bytes());
    let crc = crc32fast::hash(&oversize[12..29]);
    oversize[29..33].copy_from_slice(&crc.to_be_bytes());
    assert!(inspect("image", &oversize).is_err());
}

#[test]
fn wave_checks_format_rate_alignment_and_data_length() {
    let bytes = wave_bytes();
    let info = inspect("audio", &bytes).unwrap();
    // Optional odd-sized RIFF chunks have one pad byte outside their declared size.
    let mut with_metadata = bytes.clone();
    with_metadata.splice(36..36, *b"JUNK\x01\0\0\0x\0");
    let size = (with_metadata.len() - 8) as u32;
    with_metadata[4..8].copy_from_slice(&size.to_le_bytes());
    assert_eq!(
        inspect("audio", &with_metadata).unwrap()["duration_ms"],
        info["duration_ms"]
    );
    assert_eq!(info["duration_ms"], 100);
    assert_eq!(info["channels"], 1);
    assert_eq!(info["sample_rate"], 8000);
    for index in [4, 8, 16, 20, 22, 24, 28, 32, 34, 36, 40] {
        let mut bad = bytes.clone();
        bad[index] ^= 1;
        assert!(inspect("audio", &bad).is_err());
    }
}

#[test]
fn mp4_requires_a_real_video_track_and_in_bounds_avc_samples() {
    let bytes = mp4_bytes();
    let info = inspect("video", &bytes).unwrap();
    assert_eq!(info["duration_ms"], 1000);
    assert_eq!(info["frames"], 2);
    assert_eq!(info["width"], 64);
    assert_eq!(info["height"], 64);
    // External MP4 fixture offsets: mdat size, NAL length, handler, data reference,
    // codec, timing, sample count, sample length, mdat position and sync index.
    for index in [64, 80, 459, 551, 580, 739, 787, 791, 815, 835] {
        let mut bad = bytes.clone();
        bad[index] ^= 0x80;
        assert!(inspect("video", &bad).is_err(), "offset {index}");
    }
}
