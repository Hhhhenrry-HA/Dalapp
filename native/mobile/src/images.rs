//! Android's platform JPEG / WebP decoder; discard pixels, keep original bytes.
use crate::{Bridge, Code};
use dalapp_kernel::{Error, Result, resources::MAX_INPUT_BYTES};
use dalapp_resident::ToolHost;
use jni::{
    JNIEnv, JavaVM,
    objects::{JByteArray, JObject, JValue},
};
use serde_json::{Value, json};

pub(super) fn install(env: &JNIEnv, host: ToolHost) -> Bridge<ToolHost> {
    let vm = env.get_java_vm().map_err(|_| Code::Storage)?;
    let renderer = env.get_java_vm().map_err(|_| Code::Storage)?;
    Ok(host
        .with_image_decoder(move |bytes| inspect(&vm, bytes))
        .with_portrait_renderer(move |bytes, v5| render_portrait(&renderer, bytes, v5)))
}

fn decode<'local>(
    env: &mut JNIEnv<'local>,
    data: &JByteArray,
    options: &JObject,
    bounds: bool,
) -> jni::errors::Result<JObject<'local>> {
    let length = env.get_array_length(data)?;
    env.set_field(
        options,
        "inJustDecodeBounds",
        "Z",
        JValue::Bool(bounds.into()),
    )?;
    env.call_static_method(
        "android/graphics/BitmapFactory",
        "decodeByteArray",
        "([BIILandroid/graphics/BitmapFactory$Options;)Landroid/graphics/Bitmap;",
        &[
            JValue::Object(data),
            JValue::Int(0),
            JValue::Int(length),
            JValue::Object(options),
        ],
    )?
    .l()
}

// Character references are fitted onto one of the service's supported canvases.
// The approved original stays in the contact; only this transient copy travels.
fn canvas(width: i32, height: i32, v5: bool) -> (i32, i32) {
    let ratio = (width as f64 / height as f64).ln();
    let distance = |(x, y): (i32, i32)| ((x as f64 / y as f64).ln() - ratio).abs();
    let mut best = if v5 { (256, 4096) } else { (1024, 1536) };
    let mut consider = |candidate| {
        if distance(candidate) < distance(best) {
            best = candidate;
        }
    };
    if v5 {
        for blocks in (17..=64).rev() {
            consider((256 / blocks * 64, blocks * 64));
        }
        consider((1024, 1024));
        for blocks in 17..=64 {
            consider((blocks * 64, 256 / blocks * 64));
        }
    } else {
        consider((1472, 1472));
        consider((1536, 1024));
    }
    best
}

fn render_portrait(vm: &JavaVM, bytes: &[u8], v5: bool) -> Result<Vec<u8>> {
    use jni::objects::JValueGen::{Bool, Int, Object};
    let mut env = vm.attach_current_thread().map_err(|_| Error::Storage)?;
    let result=env.with_local_frame(40, |env|->jni::errors::Result<Option<Vec<u8>>>{
        let data=env.byte_array_from_slice(bytes)?;
        let opts=env.new_object("android/graphics/BitmapFactory$Options","()V",&[])?;
        decode(env,&data,&opts,true)?;
        let w=env.get_field(&opts,"outWidth","I")?.i()?;
        let h=env.get_field(&opts,"outHeight","I")?.i()?;
        if !(1..=16384).contains(&w)||!(1..=16384).contains(&h){return Ok(None)}
        let (width,height)=canvas(w,h,v5);
        let scale=(width as f64/w as f64).min(height as f64/h as f64);
        let dw=((w as f64*scale).round() as i32).clamp(1,width);
        let dh=((h as f64*scale).round() as i32).clamp(1,height);
        let (x,y)=((width-dw)/2,(height-dh)/2);
        let mut sample=1;
        while w.max(h)/sample > width.max(height)*2 {sample*=2;}
        env.set_field(&opts,"inSampleSize","I",Int(sample))?;
        let source=decode(env,&data,&opts,false)?;
        if source.is_null(){return Ok(None)}
        let argb=env.get_static_field("android/graphics/Bitmap$Config","ARGB_8888","Landroid/graphics/Bitmap$Config;")?.l()?;
        let dest=env.call_static_method("android/graphics/Bitmap","createBitmap","(IILandroid/graphics/Bitmap$Config;)Landroid/graphics/Bitmap;",&[Int(width),Int(height),Object(&argb)])?.l()?;
        env.call_method(&dest,"eraseColor","(I)V",&[Int(-16777216)])?;
        env.call_method(&dest,"setHasAlpha","(Z)V",&[Bool(0)])?;
        let canvas=env.new_object("android/graphics/Canvas","(Landroid/graphics/Bitmap;)V",&[Object(&dest)])?;
        let area=env.new_object("android/graphics/Rect","(IIII)V",&[Int(x),Int(y),Int(x+dw),Int(y+dh)])?;
        let paint=env.new_object("android/graphics/Paint","(I)V",&[Int(2)])?;
        env.call_method(&canvas,"drawBitmap","(Landroid/graphics/Bitmap;Landroid/graphics/Rect;Landroid/graphics/Rect;Landroid/graphics/Paint;)V",&[Object(&source),Object(&JObject::null()),Object(&area),Object(&paint)])?;
        env.call_method(&source,"recycle","()V",&[])?;
        let png=env.get_static_field("android/graphics/Bitmap$CompressFormat","PNG","Landroid/graphics/Bitmap$CompressFormat;")?.l()?;
        let out=env.new_object("java/io/ByteArrayOutputStream","()V",&[])?;
        let ok=env.call_method(&dest,"compress","(Landroid/graphics/Bitmap$CompressFormat;ILjava/io/OutputStream;)Z",&[Object(&png),Int(100),Object(&out)])?.z()?;
        env.call_method(&dest,"recycle","()V",&[])?;
        if !ok {return Ok(None)}
        let data=JByteArray::from(env.call_method(&out,"toByteArray","()[B",&[])?.l()?);
        Ok(Some(env.convert_byte_array(data)?))
    });
    if env.exception_check().unwrap_or(true) {
        env.exception_clear().map_err(|_| Error::Storage)?;
        return Err(Error::Content);
    }
    result.map_err(|_| Error::Content)?.ok_or(Error::Content)
}

fn inspect(vm: &JavaVM, bytes: &[u8]) -> Result<Value> {
    if bytes.len() > MAX_INPUT_BYTES {
        return Err(Error::Budget);
    }
    let (mime, ext) = if bytes.starts_with(b"\xff\xd8\xff") && bytes.ends_with(b"\xff\xd9") {
        ("image/jpeg", "jpg")
    } else if bytes.starts_with(b"RIFF")
        && bytes.len() >= 20
        && &bytes[8..12] == b"WEBP"
        && bytes[4..8] == ((bytes.len() - 8) as u32).to_le_bytes()
    {
        // A bitmap decode covers one frame only. Do not certify an animation from it.
        if &bytes[12..16] == b"VP8X" && bytes.get(20).is_none_or(|flags| flags & 2 != 0) {
            return Err(Error::Content);
        }
        ("image/webp", "webp")
    } else {
        return Err(Error::Content);
    };
    let mut env = vm.attach_current_thread().map_err(|_| Error::Storage)?;
    let size = env.with_local_frame(20, |env| -> jni::errors::Result<Option<(i32, i32, bool)>> {
        let data = env.byte_array_from_slice(bytes)?;
        let options = env.new_object("android/graphics/BitmapFactory$Options", "()V", &[])?;
        decode(env, &data, &options, true)?;
        let w = env.get_field(&options, "outWidth", "I")?.i()?;
        let h = env.get_field(&options, "outHeight", "I")?.i()?;
        if !(1..=16384).contains(&w) || !(1..=16384).contains(&h) || w * h > 8_388_608 {
            return Ok(None);
        }
        let actual = env
            .get_field(&options, "outMimeType", "Ljava/lang/String;")?
            .l()?;
        if actual.is_null() {
            return Ok(None);
        }
        let actual: String = env.get_string(&actual.into())?.into();
        if actual != mime {
            return Ok(None);
        }
        let bitmap = decode(env, &data, &options, false)?;
        if bitmap.is_null() {
            return Ok(None);
        }
        let alpha = env.call_method(&bitmap, "hasAlpha", "()Z", &[])?.z()?;
        env.call_method(&bitmap, "recycle", "()V", &[])?;
        Ok(Some((w, h, alpha)))
    });
    if env.exception_check().unwrap_or(true) {
        let _ = env.exception_clear();
        return Err(Error::Content);
    }
    let (width, height, alpha) = size.map_err(|_| Error::Content)?.ok_or(Error::Content)?;
    Ok(
        json!({"kind":"image","bytes":bytes.len(),"mime":mime,"extension":ext,
        "hasAlpha":alpha,"width":width,"height":height,"duration_ms":null}),
    )
}
