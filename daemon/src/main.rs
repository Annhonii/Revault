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
use std::os::unix::fs::{lchown, MetadataExt};
use std::os::unix::io::AsRawFd;
use std::os::unix::net::{SocketAddr, UnixListener, UnixStream};
use std::path::{Path, PathBuf};

const SOCKET: &str = "revaultd";
const CLIENT: &str = "com.annhonii.revault";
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
    io::Error::new(io::ErrorKind::Other, msg.to_string())
}

fn peer_uid(s: &UnixStream) -> io::Result<u32> {
    let mut c = Ucred { pid: 0, uid: u32::MAX, gid: 0 };
    let mut len = std::mem::size_of::<Ucred>() as u32;
    // SOL_SOCKET = 1, SO_PEERCRED = 17 (arm64 and x86_64)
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
    let n = unsafe { lgetxattr(p.as_ptr(), XATTR.as_ptr().cast(), buf.as_mut_ptr().cast(), buf.len()) };
    if n < 0 {
        return Err(io::Error::last_os_error());
    }
    buf.truncate(n as usize);
    Ok(buf)
}

fn set_label(p: &Path, label: &[u8]) -> io::Result<()> {
    let p = cpath(p)?;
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
    ]
}

struct Owner {
    uid: u32,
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
    Ok(Owner { uid, cache_gid, label: label_of(root)? })
}

fn restore(pkg: &str, input: &mut impl io::Read) -> io::Result<()> {
    let roots = data_roots(pkg);
    let owners: Vec<Option<Owner>> = roots
        .iter()
        .map(|r| if r.is_dir() { owner_of(r).map(Some) } else { Ok(None) })
        .collect::<io::Result<_>>()?;
    archive::unpack(&roots, input, &|i, rel, path| {
        let o = owners[i].as_ref().ok_or_else(|| err("app not installed"))?;
        let cache = rel.starts_with("cache") || rel.starts_with("code_cache");
        lchown(path, Some(o.uid), Some(if cache { o.cache_gid } else { o.uid }))?;
        set_label(path, &o.label)
    })
}

fn handle(stream: UnixStream) -> io::Result<()> {
    let allowed = fs::metadata(format!("/data/user/0/{CLIENT}"))?.uid();
    if peer_uid(&stream)? != allowed {
        return Err(err("caller is not ReVault"));
    }
    let mut reader = BufReader::new(stream.try_clone()?);
    let mut writer = BufWriter::new(stream);
    let mut line = String::new();
    io::Read::take(&mut reader, 256).read_line(&mut line)?;
    let (cmd, pkg) = line.trim_end().split_once(' ').ok_or_else(|| err("bad request"))?;
    if !valid_package(pkg) {
        writer.write_all(b"ERR bad package\n")?;
        return writer.flush();
    }
    writer.write_all(b"OK\n")?;
    writer.flush()?;
    match cmd {
        // The trailing OK tells the app the archive is complete; a failed pack never sends it.
        "BACKUP" => {
            archive::pack(&data_roots(pkg), &mut writer)?;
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
