//! Small libcurl.so.4 ABI surface. Resolve the system library once, before
//! starting workers; no target libcurl headers or import libraries at build time.
use std::{
    ffi::{CStr, c_char, c_int, c_long, c_uint, c_void},
    sync::OnceLock,
};

pub(super) type Ptr = *mut c_void;
pub(super) type Write = unsafe extern "C" fn(*mut c_char, usize, usize, Ptr) -> usize;
pub(super) type Before = unsafe extern "C" fn(Ptr, *mut c_char, *mut c_char, c_int, c_int) -> c_int;
pub(super) type Progress = unsafe extern "C" fn(Ptr, i64, i64, i64, i64) -> c_int;

// Only the stable CURLVERSION_FIRST prefix of curl_version_info_data.
#[repr(C)]
pub(super) struct Version {
    age: c_int,
    version: *const c_char,
    number: c_uint,
    host: *const c_char,
    features: c_int,
    ssl_version: *const c_char,
    ssl_version_num: c_long,
    libz_version: *const c_char,
    protocols: *const *const c_char,
}

#[repr(C)]
pub(super) struct EasyOption {
    name: *const c_char,
    id: c_int,
    kind: c_int,
    flags: c_uint,
}

#[repr(C)]
pub(super) struct Message {
    kind: c_int,
    easy: Ptr,
    data: MessageData,
}

#[repr(C)]
union MessageData {
    pointer: Ptr,
    result: c_int,
}

macro_rules! functions {
    ($($name:ident: $ty:ty),+ $(,)?) => {
        pub(super) struct Api {
            $(pub(super) $name: $ty,)+
        }

        impl Api {
            fn resolve(lib: Ptr) -> Option<Self> {
                Some(Self {
                    $($name: {
                        // SAFETY: the name is NUL-terminated. Each signature below
                        // follows the corresponding public libcurl C declaration.
                        let symbol = unsafe {
                            libc::dlsym(lib, concat!(stringify!($name), "\0").as_ptr().cast())
                        };
                        if symbol.is_null() {
                            return None;
                        }
                        // SAFETY: POSIX dlsym returns a function pointer for this
                        // symbol. The successfully loaded library is never unloaded.
                        unsafe { std::mem::transmute::<Ptr, $ty>(symbol) }
                    },)+
                })
            }
        }
    };
}

functions! {
    curl_global_init: unsafe extern "C" fn(c_long) -> c_int,
    curl_version_info: unsafe extern "C" fn(c_int) -> *const Version,
    curl_easy_option_by_name: unsafe extern "C" fn(*const c_char) -> *const EasyOption,
    curl_easy_init: unsafe extern "C" fn() -> Ptr,
    curl_easy_cleanup: unsafe extern "C" fn(Ptr),
    curl_easy_setopt: unsafe extern "C" fn(Ptr, c_int, ...) -> c_int,
    curl_easy_pause: unsafe extern "C" fn(Ptr, c_int) -> c_int,
    curl_slist_append: unsafe extern "C" fn(Ptr, *const c_char) -> Ptr,
    curl_slist_free_all: unsafe extern "C" fn(Ptr),
    curl_multi_init: unsafe extern "C" fn() -> Ptr,
    curl_multi_cleanup: unsafe extern "C" fn(Ptr) -> c_int,
    curl_multi_add_handle: unsafe extern "C" fn(Ptr, Ptr) -> c_int,
    curl_multi_remove_handle: unsafe extern "C" fn(Ptr, Ptr) -> c_int,
    curl_multi_perform: unsafe extern "C" fn(Ptr, *mut c_int) -> c_int,
    curl_multi_poll: unsafe extern "C" fn(Ptr, Ptr, c_uint, c_int, *mut c_int) -> c_int,
    curl_multi_info_read: unsafe extern "C" fn(Ptr, *mut c_int) -> *const Message,
}

impl Api {
    pub(super) fn system() -> Option<&'static Self> {
        static LIB: OnceLock<Option<Api>> = OnceLock::new();
        LIB.get_or_init(Self::load).as_ref()
    }

    fn load() -> Option<Self> {
        // SAFETY: resolve the installed ABI, without making its symbols global.
        let lib =
            unsafe { libc::dlopen(c"libcurl.so.4".as_ptr(), libc::RTLD_NOW | libc::RTLD_LOCAL) };
        if lib.is_null() {
            return None;
        }
        let Some(api) = Self::resolve(lib) else {
            // SAFETY: no pointer escaped from a failed symbol lookup.
            unsafe { libc::dlclose(lib) };
            return None;
        };
        const CURL_GLOBAL_DEFAULT: c_long = 3;
        const REQUIRED: c_int = (1 << 2) | (1 << 7); // SSL and ASYNCHDNS
        // SAFETY: one process-lifetime initialization. The library and global
        // state must outlive every easy handle and asynchronous resolver.
        unsafe {
            if (api.curl_global_init)(CURL_GLOBAL_DEFAULT) != 0 {
                return None;
            }
            let version = (api.curl_version_info)(0).as_ref()?;
            // 7.80.0 introduced PREREQFUNCTION: the boundary before dispatch.
            if version.number < 0x075000 || version.features & REQUIRED != REQUIRED {
                return None;
            }
            let mut protocols = version.protocols;
            let mut http = false;
            let mut https = false;
            while !(*protocols).is_null() {
                let protocol = CStr::from_ptr(*protocols);
                http |= protocol == c"http";
                https |= protocol == c"https";
                protocols = protocols.add(1);
            }
            (http && https && api.option(c"PREREQFUNCTION").is_some()).then_some(api)
        }
    }

    pub(super) fn option(&self, name: &CStr) -> Option<c_int> {
        // SAFETY: libcurl owns the immutable option table.
        unsafe { Some((self.curl_easy_option_by_name)(name.as_ptr()).as_ref()?.id) }
    }

    pub(super) fn complete(&self, multi: Ptr, easy: Ptr) -> bool {
        let mut left = 0;
        // SAFETY: exactly one handle is registered. CURLMSG_DONE selects
        // the CURLcode union field and remains valid until handle removal.
        unsafe {
            let msg = (self.curl_multi_info_read)(multi, &mut left);
            msg.as_ref()
                .is_some_and(|m| m.kind == 1 && m.easy == easy && m.data.result == 0)
        }
    }
}
