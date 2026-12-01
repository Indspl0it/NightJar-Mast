//! EFS2 paths: canonical form and path-shape checks.
//!
//! Every path is checked before a request leaves the bridge. A valid path is canonical:
//!
//! * it starts with `/`;
//! * its components are separated by one `/`, with no empty component and no trailing `/`
//!   (only the root `/` ends with `/`);
//! * no component is `.` or `..`;
//! * it holds only printable ASCII without space and backslash, so no NUL can cut the path
//!   short on the modem side;
//! * it is at most [`MAX_PATH_LEN`] bytes, and each component at most [`MAX_NAME_LEN`] bytes.
//!
//! Any valid path may be read, listed or written: there is no allow-list. Only the shape
//! of the path is checked.
//!
//! A string check cannot see symbolic links on the modem. The client checks the type of each
//! component below [`ITEM_FILES_ROOT`] with directory listings before it opens a path there,
//! so an item file is a regular file (see [`crate::client`]).

use std::fmt;

use thiserror::Error;

/// The longest path the client sends, in bytes, without the closing NUL.
pub const MAX_PATH_LEN: usize = 255;

/// The longest component (file or directory name) the client accepts, in bytes.
pub const MAX_NAME_LEN: usize = 128;

/// The subtree of the NV item files. The client checks the type of each component below it.
pub const ITEM_FILES_ROOT: &str = "/nv/item_files";

/// Why a path was refused. Nothing was sent.
#[derive(Debug, Clone, PartialEq, Eq, Error)]
#[non_exhaustive]
pub enum PathError {
    /// The path is empty.
    #[error("EFS2 path is empty")]
    Empty,
    /// The path does not start with `/`.
    #[error("EFS2 path is not absolute")]
    NotAbsolute,
    /// The path is longer than [`MAX_PATH_LEN`].
    #[error("EFS2 path is {len} bytes, the limit is {} bytes", MAX_PATH_LEN)]
    TooLong {
        /// The path length in bytes.
        len: usize,
    },
    /// A component is longer than [`MAX_NAME_LEN`].
    #[error(
        "EFS2 path component is {len} bytes, the limit is {} bytes",
        MAX_NAME_LEN
    )]
    NameTooLong {
        /// The component length in bytes.
        len: usize,
    },
    /// The path holds a byte that is not printable ASCII, a space or a backslash.
    #[error("EFS2 path holds the byte 0x{byte:02X}, which is not allowed")]
    BadByte {
        /// The byte that is not allowed.
        byte: u8,
    },
    /// The path holds an empty component (`//`) or ends with `/`.
    #[error("EFS2 path has an empty component")]
    EmptyComponent,
    /// The path holds a `.` or `..` component.
    #[error("EFS2 path has a dot component")]
    DotComponent,
}

/// A canonical EFS2 path. Making one checks every rule in the module documentation.
#[derive(Debug, Clone, PartialEq, Eq, Hash)]
pub struct Efs2Path(String);

impl Efs2Path {
    /// The root directory `/`.
    pub fn root() -> Self {
        Self(String::from("/"))
    }

    /// Checks `path` and makes a canonical path.
    ///
    /// # Errors
    /// The [`PathError`] for the first rule that `path` breaks.
    pub fn parse(path: &str) -> Result<Self, PathError> {
        if path.is_empty() {
            return Err(PathError::Empty);
        }
        if path.len() > MAX_PATH_LEN {
            return Err(PathError::TooLong { len: path.len() });
        }
        if let Some(&byte) = path.as_bytes().iter().find(|b| !is_path_byte(**b)) {
            return Err(PathError::BadByte { byte });
        }
        let Some(rest) = path.strip_prefix('/') else {
            return Err(PathError::NotAbsolute);
        };
        if rest.is_empty() {
            return Ok(Self::root());
        }
        for component in rest.split('/') {
            check_component(component)?;
        }
        Ok(Self(path.to_owned()))
    }

    /// The path text, without a closing NUL.
    pub fn as_str(&self) -> &str {
        &self.0
    }

    /// True for the root `/`.
    pub fn is_root(&self) -> bool {
        self.0 == "/"
    }

    /// The components after the root, in order. The root has none.
    pub fn components(&self) -> impl Iterator<Item = &str> {
        self.0.split('/').filter(|c| !c.is_empty())
    }

    /// The parent directory and the last component, or `None` for the root.
    pub fn split_last(&self) -> Option<(Efs2Path, &str)> {
        if self.is_root() {
            return None;
        }
        let (parent, name) = self.0.rsplit_once('/')?;
        let parent = if parent.is_empty() {
            Self::root()
        } else {
            Self(parent.to_owned())
        };
        Some((parent, name))
    }

    /// The path of `name` inside this directory.
    ///
    /// # Errors
    /// The [`PathError`] when `name` is not a valid component or the result is too long.
    pub fn join(&self, name: &str) -> Result<Self, PathError> {
        check_component(name)?;
        let joined = if self.is_root() {
            format!("/{name}")
        } else {
            format!("{}/{name}", self.0)
        };
        Self::parse(&joined)
    }

    /// True when this path is [`ITEM_FILES_ROOT`] or inside it.
    pub fn in_item_files(&self) -> bool {
        match self.0.strip_prefix(ITEM_FILES_ROOT) {
            Some(rest) => rest.is_empty() || rest.starts_with('/'),
            None => false,
        }
    }

    /// The components inside [`ITEM_FILES_ROOT`], or `None` when the path is outside it.
    /// The root itself has none.
    pub fn components_below_item_files(&self) -> Option<impl Iterator<Item = &str>> {
        let rest = self.0.strip_prefix(ITEM_FILES_ROOT)?;
        if !(rest.is_empty() || rest.starts_with('/')) {
            return None;
        }
        Some(rest.split('/').filter(|c| !c.is_empty()))
    }
}

impl fmt::Display for Efs2Path {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&self.0)
    }
}

/// Printable ASCII without space and backslash. `/` is allowed here and split later.
fn is_path_byte(byte: u8) -> bool {
    byte.is_ascii_graphic() && byte != b'\\'
}

fn check_component(component: &str) -> Result<(), PathError> {
    if component.is_empty() {
        return Err(PathError::EmptyComponent);
    }
    if component == "." || component == ".." {
        return Err(PathError::DotComponent);
    }
    if component.len() > MAX_NAME_LEN {
        return Err(PathError::NameTooLong {
            len: component.len(),
        });
    }
    if let Some(&byte) = component
        .as_bytes()
        .iter()
        .find(|b| !is_path_byte(**b) || **b == b'/')
    {
        return Err(PathError::BadByte { byte });
    }
    Ok(())
}
