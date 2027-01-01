//! Root helper that reads and writes private app data for the ReVault app.
mod archive;

use std::ffi::{c_char, c_int, c_void, CString};
use std::fs;
use std::io::{self, BufRead, BufReader, BufWriter, Write};
#[cfg(target_os = "android")]
use std::os::android::net::SocketAddrExt;
#[cfg(target_os = "linux")]
use std::os::linux::net::SocketAddrExt;
use std::os::unix::ffi::OsStrExt;
use std::os::unix::fs::{lchown, MetadataExt, PermissionsExt};
use std::os::unix::io::AsRawFd;
use std::os::unix::net::{SocketAddr, UnixListener, UnixStream};
use std::path::{Path, PathBuf};

const SOCKET: &str = "revaultd";
const CLIENT: &str = "com.annhonii.revault";
// AIDs that own Android/data and Android/obb
const EXT_DATA_GID: u32 = 1078;
const EXT_OBB_GID: u32 = 1079;
// Holds the Quick Settings tile sizes; the only SystemUI file the app may touch.
const QS_PREFS: &str = "/data/user_de/0/com.android.systemui/shared_prefs/quick_settings_prefs.xml";
const XATTR: &[u8] = b"security.selinux\0";

#[repr(C)]
struct Ucred {
    pid: i32,
    uid: u32,
    gid: u32,
}

extern "C" {
    fn getsockopt(fd: c_int, level: c_int, name: c_int, val: *mut c_void, len: *mut u32) -> c_int;
    fn lgetxattr(path: *const c_char, name: *const c_char, val: *mut c_void, size: usize) -> isize;
    fn lsetxattr(path: *const c_char, name: *const c_char, val: *const c_void, size: usize, flags: c_int) -> c_int;
}

fn err(msg: &str) -> io::Error {
    io::Error::other(msg)
}

fn peer_uid(s: &UnixStream) -> io::Result<u32> {
    let mut c = Ucred { pid: 0, uid: u32::MAX, gid: 0 };
    let mut len = std::mem::size_of::<Ucred>() as u32;
    // SOL_SOCKET = 1, SO_PEERCRED = 17 (arm64 and x86_64)
    // SAFETY: the fd is open, and `c` and `len` are valid for writes of the size passed in `len`.
    let r = unsafe { getsockopt(s.as_raw_fd(), 1, 17, &mut c as *mut _ as *mut c_void, &mut len) };
    if r == 0 {
        Ok(c.uid)
    } else {
        Err(io::Error::last_os_error())
    }
}

fn cpath(p: &Path) -> io::Result<CString> {
    CString::new(p.as_os_str().as_bytes()).map_err(|_| err("bad path"))
}

fn label_of(p: &Path) -> io::Result<Vec<u8>> {
    let p = cpath(p)?;
    let mut buf = vec![0u8; 256];
    // SAFETY: both strings are NUL-terminated and `buf` is writable for `buf.len()` bytes.
    let n = unsafe { lgetxattr(p.as_ptr(), XATTR.as_ptr().cast(), buf.as_mut_ptr().cast(), buf.len()) };
    if n < 0 {
        return Err(io::Error::last_os_error());
    }
    buf.truncate(n as usize);
    Ok(buf)
}

fn set_label(p: &Path, label: &[u8]) -> io::Result<()> {
    let p = cpath(p)?;
    // SAFETY: both strings are NUL-terminated and `label` is readable for `label.len()` bytes.
    let r = unsafe { lsetxattr(p.as_ptr(), XATTR.as_ptr().cast(), label.as_ptr().cast(), label.len(), 0) };
    if r == 0 {
        Ok(())
    } else {
        Err(io::Error::last_os_error())
    }
}

fn valid_package(p: &str) -> bool {
    p.len() <= 200
        && p.contains('.')
        && !p.contains("..")
        && !p.starts_with('.')
        && !p.ends_with('.')
        && p != CLIENT
        && p.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'.' || b == b'_')
}

fn data_roots(pkg: &str) -> Vec<PathBuf> {
    vec![
        PathBuf::from(format!("/data/user/0/{pkg}")),
        PathBuf::from(format!("/data/user_de/0/{pkg}")),
        PathBuf::from(format!("/data/media/0/Android/data/{pkg}")),
        PathBuf::from(format!("/data/media/0/Android/obb/{pkg}")),
    ]
}

struct Owner {
    uid: u32,
    gid: u32,
    cache_gid: u32,
    label: Vec<u8>,
}

/// Read from the freshly installed app's dirs, before anything is replaced.
fn owner_of(root: &Path) -> io::Result<Owner> {
    let uid = fs::symlink_metadata(root)?.uid();
    if uid < 10000 {
        return Err(err("system uid apps are not supported"));
    }
    let cache_gid = fs::symlink_metadata(root.join("cache")).map(|m| m.gid()).unwrap_or(uid);
    Ok(Owner { uid, gid: uid, cache_gid, label: label_of(root)? })
}

/// A fresh install has no Android/data or obb dir yet, so create it.
fn external_owner(root: &Path, uid: u32, gid: u32) -> io::Result<Owner> {
    let parent = root.parent().ok_or_else(|| err("bad path"))?;
    let label = label_of(parent)?;
    if !root.is_dir() {
        fs::create_dir(root)?;
        lchown(root, Some(uid), Some(gid))?;
        set_label(root, &label)?;
        fs::set_permissions(root, fs::Permissions::from_mode(0o2770))?;
    }
    Ok(Owner { uid, gid, cache_gid: gid, label })
}

fn restore(pkg: &str, input: &mut impl io::Read) -> io::Result<()> {
    let roots = data_roots(pkg);
    let uid = owner_of(&roots[0])?.uid;
    let mut owners = Vec::new();
    for (i, root) in roots.iter().enumerate() {
        owners.push(match i {
            2 => Some(external_owner(root, uid, EXT_DATA_GID)?),
            3 => Some(external_owner(root, uid, EXT_OBB_GID)?),
            _ if root.is_dir() => Some(owner_of(root)?),
            _ => None,
        });
    }
    archive::unpack(&roots, input, &|i, rel, path| {
        let o = owners[i].as_ref().ok_or_else(|| err("app not installed"))?;
        let cache = rel.starts_with("cache") || rel.starts_with("code_cache");
        lchown(path, Some(o.uid), Some(if cache { o.cache_gid } else { o.gid }))?;
        set_label(path, &o.label)
    })
}

/// Replaces the file through a temp copy that keeps the old owner and label.
fn write_qs_prefs(data: &[u8]) -> io::Result<()> {
    if !data.trim_ascii_end().ends_with(b"</map>") {
        return Err(err("incomplete preferences file"));
    }
    let target = Path::new(QS_PREFS);
    let dir = target.parent().ok_or_else(|| err("bad path"))?;
    // A new ROM may not have written the file yet; the directory has the same owner.
    let like = if target.is_file() { target } else { dir };
    let meta = fs::symlink_metadata(like)?;
    let label = label_of(like)?;
    let temp = dir.join("quick_settings_prefs.revault");
    fs::write(&temp, data)?;
    lchown(&temp, Some(meta.uid()), Some(meta.gid()))?;
    set_label(&temp, &label)?;
    fs::set_permissions(&temp, fs::Permissions::from_mode(0o660))?;
    fs::rename(&temp, target)
}

fn handle(stream: UnixStream) -> io::Result<()> {
    let allowed = fs::metadata(format!("/data/user/0/{CLIENT}"))?.uid();
    if peer_uid(&stream)? != allowed {
        return Err(err("caller is not ReVault"));
    }
    let mut reader = BufReader::new(stream.try_clone()?);
    let mut writer = BufWriter::with_capacity(1 << 18, stream);
    let mut line = String::new();
    io::Read::take(&mut reader, 256).read_line(&mut line)?;
    // "BACKUP <pkg> <flags>" or "RESTORE <pkg>"
    let mut parts = line.split_whitespace();
    let (cmd, pkg) = parts.next().zip(parts.next()).ok_or_else(|| err("bad request"))?;
    let flags: u8 = parts.next().and_then(|f| f.parse().ok()).unwrap_or(0);
    // "QSGET -" and "QSSET -" work on one fixed file and take no package.
    if cmd == "QSGET" || cmd == "QSSET" {
        writer.write_all(b"OK\n")?;
        writer.flush()?;
        if cmd == "QSGET" {
            writer.write_all(&fs::read(QS_PREFS)?)?;
            writer.write_all(b"OK\n")?;
        } else {
            let mut data = Vec::new();
            io::Read::read_to_end(&mut io::Read::take(&mut reader, 1 << 20), &mut data)?;
            match write_qs_prefs(&data) {
                Ok(()) => writer.write_all(b"OK\n")?,
                Err(e) => writeln!(writer, "ERR {e}")?,
            }
        }
        return writer.flush();
    }
    if !valid_package(pkg) {
        writer.write_all(b"ERR bad package\n")?;
        return writer.flush();
    }
    writer.write_all(b"OK\n")?;
    writer.flush()?;
    match cmd {
        // The trailing OK tells the app the archive is complete; a failed pack never sends it.
        "BACKUP" => {
            // flags: 1 app data, 2 protected data, 4 external files, 8 skip cache
            let mask = (flags & 3) | if flags & 4 != 0 { 0b1100 } else { 0 };
            archive::pack(&data_roots(pkg), mask, flags & 8 != 0, &mut writer)?;
            writer.write_all(b"OK\n")?;
            writer.flush()
        }
        "RESTORE" => {
            match restore(pkg, &mut reader) {
                Ok(()) => writer.write_all(b"OK\n")?,
                Err(e) => writeln!(writer, "ERR {e}")?,
            }
            writer.flush()
        }
        _ => Err(err("unknown command")),
    }
}

fn main() -> io::Result<()> {
    let listener = UnixListener::bind_addr(&SocketAddr::from_abstract_name(SOCKET)?)?;
    for stream in listener.incoming() {
        if let Err(e) = stream.and_then(handle) {
            eprintln!("revaultd: {e}");
        }
    }
    Ok(())
}
