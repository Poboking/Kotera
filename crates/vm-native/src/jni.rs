//! JNI 出口（Kotlin 侧 `com.kotera.port.core.nativevm.NativeFlatApi` 逐字符对应）。
//!
//! 冷边界：每个语句块一次 `buildBlock` 调用，回传 `ByteArray`；热执行路径内零 JNI。
//! 句柄由内部表管理，Kotlin 永远拿不到裸指针。

use crate::Image;
use jni::errors::{Result as JniResult, ThrowRuntimeExAndDefault};
use jni::objects::{JByteArray, JClass, JIntArray, JLongArray, JObject, JObjectArray, JString};
use jni::sys::{jint, jobjectArray, jlong, jstring};
use jni::{Env, EnvUnowned};
use std::collections::HashMap;
use std::sync::atomic::{AtomicI64, Ordering};
use std::sync::{Arc, Mutex, OnceLock};

static REGISTRY: OnceLock<Mutex<HashMap<i64, Arc<Image>>>> = OnceLock::new();
static NEXT_ID: AtomicI64 = AtomicI64::new(1);
static LAST_ERROR: Mutex<String> = Mutex::new(String::new());
static META_ERROR: Mutex<String> = Mutex::new(String::new());

fn set_meta_error(msg: impl Into<String>) {
    if let Ok(mut g) = META_ERROR.lock() {
        *g = msg.into();
    }
}

fn registry() -> &'static Mutex<HashMap<i64, Arc<Image>>> {
    REGISTRY.get_or_init(|| Mutex::new(HashMap::new()))
}

fn set_error(msg: impl Into<String>) {
    if let Ok(mut g) = LAST_ERROR.lock() {
        *g = msg.into();
    }
}

#[no_mangle]
pub extern "system" fn Java_com_kotera_port_core_nativevm_NativeFlatApi_openImage<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    path: JString<'local>,
    enums: JByteArray<'local>,
) -> jlong {
    env.with_env(|env| -> JniResult<jlong> {
        #[allow(deprecated)]
        let path_str = match env.get_string(&path) {
            Ok(v) => v.to_string(),
            Err(e) => {
                set_error(format!("openImage: 路径解码失败: {e}"));
                return Ok(0);
            }
        };
        let blob = match env.convert_byte_array(&enums) {
            Ok(v) => v,
            Err(e) => {
                set_error(format!("openImage: 枚举表解码失败: {e}"));
                return Ok(0);
            }
        };
        match Image::open(&path_str, &blob) {
            Ok(img) => {
                let id = NEXT_ID.fetch_add(1, Ordering::SeqCst);
                registry().lock().unwrap().insert(id, Arc::new(img));
                Ok(id)
            }
            Err(e) => {
                set_error(e);
                Ok(0)
            }
        }
    })
    .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_com_kotera_port_core_nativevm_NativeFlatApi_closeImage<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    handle: jlong,
) {
    let _ = env.with_env(|_env: &mut Env<'_>| -> JniResult<()> {
        if handle != 0 {
            registry().lock().unwrap().remove(&handle);
        }
        Ok(())
    });
}

fn to_int_array<'local>(env: &mut Env<'local>, data: &[i32]) -> JniResult<JObject<'local>> {
    let arr = JIntArray::new(env, data.len())?;
    arr.set_region(env, 0, data)?;
    Ok(JObject::from(arr))
}

/// 直接从 Rust `&str` 走 `NewString(jchar*)` 建 Java String 数组：
/// 不生成 MUTF-8 中间缓冲、逐串 `DeleteLocalRef`（块内串数可达数千，避免局部引用表膨胀）。
fn to_string_array<'local>(
    env: &mut Env<'local>,
    strings: &[(u32, &str)],
) -> JniResult<JObject<'local>> {
    let str_class = env.find_class(jni::jni_str!("java/lang/String"))?;
    let raw = env.get_raw();
    // SAFETY: raw 来自当前线程有效 Env；接口表调用遵循 JNI 规范。
    let iface: *const jni::sys::JNINativeInterface_ = unsafe { *raw };
    let mut utf16: Vec<u16> = Vec::with_capacity(128);
    let sarr = unsafe {
        ((*iface).v1_1.NewObjectArray)(
            raw,
            strings.len() as jint,
            str_class.as_raw(),
            std::ptr::null_mut(),
        )
    };
    if env.exception_check() || sarr.is_null() {
        return Err(jni::errors::Error::JavaException);
    }
    for (i, (_, text)) in strings.iter().enumerate() {
        utf16.clear();
        for ch in text.chars() {
            let cp = ch as u32;
            if cp <= 0xFFFF {
                utf16.push(cp as u16);
            } else {
                let v = cp - 0x10000;
                utf16.push((0xD800 + (v >> 10)) as u16);
                utf16.push((0xDC00 + (v & 0x3FF)) as u16);
            }
        }
        let js = unsafe { ((*iface).v1_1.NewString)(raw, utf16.as_ptr(), utf16.len() as jint) };
        if env.exception_check() || js.is_null() {
            return Err(jni::errors::Error::JavaException);
        }
        unsafe {
            ((*iface).v1_1.SetObjectArrayElement)(raw, sarr, i as jint, js);
            ((*iface).v1_1.DeleteLocalRef)(raw, js as jni::sys::jobject);
        }
        if env.exception_check() {
            return Err(jni::errors::Error::JavaException);
        }
    }
    Ok(unsafe { JObject::from_raw(env, sarr as jni::sys::jobject) })
}

/// 直接产出 `Object[] { int[] ops, int[] heads, int[] lines, int[] stream, int[] extraIds,
/// String[] strings }`：每块一次 JNI 调用即可让 Kotlin 侧直接持有最终数组，
/// 不再经 `byte[]` 中转与 Kotlin 侧逐字节解析/严格 UTF-8 再解码（零二次拷贝）。
#[no_mangle]
pub extern "system" fn Java_com_kotera_port_core_nativevm_NativeFlatApi_buildBlock<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    handle: jlong,
    from: jint,
    until: jint,
) -> jobjectArray {
    env.with_env(|env: &mut Env<'_>| -> JniResult<jobjectArray> {
        if from < 0 || until < 0 {
            set_error(format!("buildBlock: 区间非法 [{from}, {until})"));
            return Ok(std::ptr::null_mut());
        }
        let img = registry().lock().unwrap().get(&handle).cloned();
        let Some(img) = img else {
            set_error(format!("buildBlock: 句柄无效 {handle}"));
            return Ok(std::ptr::null_mut());
        };
        let block = match img.build_block(from as u32, until as u32) {
            Ok(b) => b,
            Err(e) => {
                set_error(e);
                return Ok(std::ptr::null_mut());
            }
        };
        let out = JObjectArray::<JObject>::new(env, 6, &JObject::null())?;
        let ops = to_int_array(env, &block.ops)?;
        out.set_element(env, 0, &ops)?;
        let heads = to_int_array(env, &block.heads)?;
        out.set_element(env, 1, &heads)?;
        let lines = to_int_array(env, &block.lines)?;
        out.set_element(env, 2, &lines)?;
        let stream = to_int_array(env, &block.stream)?;
        out.set_element(env, 3, &stream)?;
        let extra = to_int_array(env, &block.extra_ids)?;
        out.set_element(env, 4, &extra)?;
        let sobj = to_string_array(env, &block.strings)?;
        out.set_element(env, 5, &sobj)?;
        let out_obj: JObject = out.into();
        Ok(out_obj.into_raw() as jobjectArray)
    })
    .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_com_kotera_port_core_nativevm_NativeFlatApi_lastError<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
) -> jstring {
    env.with_env(|env: &mut Env<'_>| -> JniResult<jstring> {
        let msg = LAST_ERROR.lock().map(|g| g.clone()).unwrap_or_default();
        match env.new_string(msg) {
            Ok(s) => Ok(s.into_raw()),
            Err(_) => Ok(std::ptr::null_mut()),
        }
    })
    .resolve::<ThrowRuntimeExAndDefault>()
}

fn to_int_array_obj<'local>(env: &mut Env<'local>, data: &[i32]) -> JniResult<JObject<'local>> {
    let arr = JIntArray::new(env, data.len())?;
    arr.set_region(env, 0, data)?;
    Ok(JObject::from(arr))
}

fn to_long_array_obj<'local>(env: &mut Env<'local>, data: &[i64]) -> JniResult<JObject<'local>> {
    let arr = JLongArray::new(env, data.len())?;
    arr.set_region(env, 0, data)?;
    Ok(JObject::from(arr))
}

/// 字符串驻留池 → `String[]`：直接 `NewString(jchar*)`，每串建完即 `DeleteLocalRef`。
fn to_string_pool_obj<'local>(env: &mut Env<'local>, strings: &[Box<str>]) -> JniResult<JObject<'local>> {
    let str_class = env.find_class(jni::jni_str!("java/lang/String"))?;
    let raw = env.get_raw();
    // SAFETY: raw 来自当前线程有效 Env；接口表调用遵循 JNI 规范。
    let iface: *const jni::sys::JNINativeInterface_ = unsafe { *raw };
    let mut utf16: Vec<u16> = Vec::with_capacity(128);
    let sarr = unsafe {
        ((*iface).v1_1.NewObjectArray)(raw, strings.len() as jint, str_class.as_raw(), std::ptr::null_mut())
    };
    if env.exception_check() || sarr.is_null() {
        return Err(jni::errors::Error::JavaException);
    }
    for (i, text) in strings.iter().enumerate() {
        utf16.clear();
        for ch in text.chars() {
            let cp = ch as u32;
            if cp <= 0xFFFF {
                utf16.push(cp as u16);
            } else {
                let v = cp - 0x10000;
                utf16.push((0xD800 + (v >> 10)) as u16);
                utf16.push((0xDC00 + (v & 0x3FF)) as u16);
            }
        }
        let js = unsafe { ((*iface).v1_1.NewString)(raw, utf16.as_ptr(), utf16.len() as jint) };
        if env.exception_check() || js.is_null() {
            return Err(jni::errors::Error::JavaException);
        }
        unsafe {
            ((*iface).v1_1.SetObjectArrayElement)(raw, sarr, i as jint, js);
            ((*iface).v1_1.DeleteLocalRef)(raw, js as jni::sys::jobject);
        }
        if env.exception_check() {
            return Err(jni::errors::Error::JavaException);
        }
    }
    Ok(unsafe { JObject::from_raw(env, sarr as jni::sys::jobject) })
}

/// 解析 `program.meta` 为固定 43 槽的数组束（槽位与 Kotlin `NativeBootMetaBridge` 常量一一对应）。
#[no_mangle]
pub extern "system" fn Java_com_kotera_port_core_nativevm_NativeBootMetaApi_parseMeta<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
    path: JString<'local>,
    op_names: JString<'local>,
) -> jobjectArray {
    env.with_env(|env: &mut Env<'_>| -> JniResult<jobjectArray> {
        #[allow(deprecated)]
        let path_str = match env.get_string(&path) {
            Ok(v) => v.to_string(),
            Err(e) => {
                set_meta_error(format!("parseMeta: 路径解码失败: {e}"));
                return Ok(std::ptr::null_mut());
            }
        };
        #[allow(deprecated)]
        let ops = match env.get_string(&op_names) {
            Ok(v) => v.to_string(),
            Err(e) => {
                set_meta_error(format!("parseMeta: 运算符名表解码失败: {e}"));
                return Ok(std::ptr::null_mut());
            }
        };
        let data = match crate::meta::parse_file(&path_str, &ops) {
            Ok(d) => d,
            Err(e) => {
                set_meta_error(e);
                return Ok(std::ptr::null_mut());
            }
        };
        env.ensure_local_capacity(64)?;
        let out = JObjectArray::<JObject>::new(env, 43, &JObject::null())?;
        macro_rules! put_int {
            ($idx:expr, $v:expr) => {{
                let o = to_int_array_obj(env, $v)?;
                out.set_element(env, $idx, &o)?;
            }};
        }
        macro_rules! put_long {
            ($idx:expr, $v:expr) => {{
                let o = to_long_array_obj(env, $v)?;
                out.set_element(env, $idx, &o)?;
            }};
        }
        macro_rules! put_str {
            ($idx:expr, $v:expr) => {{
                let o = to_string_pool_obj(env, $v)?;
                out.set_element(env, $idx, &o)?;
            }};
        }
        put_str!(0, &data.strings);
        put_int!(1, &data.header);
        put_int!(2, &data.label_set_keys);
        put_int!(3, &data.label_set_off);
        put_int!(4, &data.label_names);
        put_int!(5, &data.label_pcs);
        put_int!(6, &data.file_keys);
        put_int!(7, &data.file_values);
        put_int!(8, &data.datasec_idx);
        put_int!(9, &data.datasec_group_off);
        put_int!(10, &data.group_expr_off);
        put_int!(11, &data.group_expr_ids);
        put_int!(12, &data.node_tag);
        put_int!(13, &data.node_line);
        put_int!(14, &data.node_col);
        put_long!(15, &data.node_ival);
        put_int!(16, &data.node_str1);
        put_int!(17, &data.node_str2);
        put_int!(18, &data.node_aux);
        put_int!(19, &data.node_child_off);
        put_int!(20, &data.node_child_cnt);
        put_int!(21, &data.children);
        put_int!(22, &data.functions);
        put_int!(23, &data.global_dims);
        put_int!(24, &data.private_dims);
        put_int!(25, &data.private_dims_dims);
        put_long!(26, &data.private_def_ints);
        put_int!(27, &data.private_def_str_ids);
        put_long!(28, &data.private_def_float_bits);
        put_int!(29, &data.macro_keys);
        put_int!(30, &data.macro_values);
        put_int!(31, &data.const_keys);
        put_long!(32, &data.const_values);
        put_int!(33, &data.str_const_keys);
        put_int!(34, &data.str_const_values);
        put_int!(35, &data.load_warn_file);
        put_int!(36, &data.load_warn_line);
        put_int!(37, &data.load_warn_msg);
        put_int!(38, &data.param_keys);
        put_int!(39, &data.param_arg_off);
        put_int!(40, &data.param_arg_nodes);
        put_int!(41, &data.method_keys);
        put_int!(42, &data.method_codes);
        let out_obj: JObject = out.into();
        Ok(out_obj.into_raw() as jobjectArray)
    })
    .resolve::<ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_com_kotera_port_core_nativevm_NativeBootMetaApi_lastError<'local>(
    mut env: EnvUnowned<'local>,
    _class: JClass<'local>,
) -> jstring {
    env.with_env(|env: &mut Env<'_>| -> JniResult<jstring> {
        let msg = META_ERROR.lock().map(|g| g.clone()).unwrap_or_default();
        match env.new_string(msg) {
            Ok(s) => Ok(s.into_raw()),
            Err(_) => Ok(std::ptr::null_mut()),
        }
    })
    .resolve::<ThrowRuntimeExAndDefault>()
}
