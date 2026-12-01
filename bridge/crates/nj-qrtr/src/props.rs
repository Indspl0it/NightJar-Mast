//! Reads one live Android system property. Android only.
//!
//! The live property service holds the value that `init` set, from every partition that the
//! phone imports. A fixed list of `build.prop` files misses OEM partitions, so the phone model
//! can read wrong there.
//!
//! This is the only module of the crate with `unsafe` code besides the socket modules. The block
//! calls one libc function with pointers to live local values and says why that is sound.

#![allow(unsafe_code)]

use std::ffi::CString;

/// The size of the value buffer, `PROP_VALUE_MAX` from `sys/system_properties.h`.
const VALUE_MAX: usize = 92;

/// The value of the system property `name`, or `None` when it is not set, is empty, or the
/// name holds a NUL byte. The value is cut at the first NUL byte and must be UTF-8.
pub fn system_property(name: &str) -> Option<String> {
    let name = CString::new(name).ok()?;
    let mut value = [0u8; VALUE_MAX];
    // SAFETY: `name` is a NUL-terminated string that lives for the whole call. `value` is a
    // writable buffer of PROP_VALUE_MAX bytes, the size that the libc function writes at most,
    // including the closing NUL byte.
    let len = unsafe { libc::__system_property_get(name.as_ptr(), value.as_mut_ptr().cast()) };
    let len = usize::try_from(len).ok().filter(|n| *n > 0)?;
    let bytes = value.get(..len.min(VALUE_MAX))?;
    let end = bytes.iter().position(|b| *b == 0).unwrap_or(bytes.len());
    let text = std::str::from_utf8(bytes.get(..end)?).ok()?.trim();
    (!text.is_empty()).then(|| text.to_owned())
}
