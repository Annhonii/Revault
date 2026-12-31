//! Wire format: entries of `kind, root, path_len(u16), path, mode(u32), [size(u64), data]`, then `E`.
use std::fs::{self, File, OpenOptions, Permissions};
use std::io::{self, Read, Write};
use std::os::unix::fs::PermissionsExt;
use std::path::{Component, Path, PathBuf};

pub const STAGE: &str = ".revault-stage";

fn bad(msg: &str) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidData, msg.to_string())
}

/// Writes every directory and regular file under each selected root (bit i of `mask`).
/// Symlinks and sockets are skipped. `skip_cache` keeps cache dirs but not their contents.
pub fn pack<W: Write>(roots: &[PathBuf], mask: u8, skip_cache: bool, out: &mut W) -> io::Result<()> {
    for (i, root) in roots.iter().enumerate() {
        if mask & (1 << i) != 0 && root.is_dir() {
            walk(i as u8, root, Path::new(""), skip_cache, out)?;
        }
    }
    out.write_all(b"E")?;
    out.flush()
}

fn header<W: Write>(out: &mut W, kind: u8, root: u8, rel: &Path, mode: u32) -> io::Result<()> {
    let p = rel.to_str().ok_or_else(|| bad("non UTF-8 path"))?.as_bytes();
    let len = u16::try_from(p.len()).map_err(|_| bad("path too long"))?;
    out.write_all(&[kind, root])?;
    out.write_all(&len.to_be_bytes())?;
    out.write_all(p)?;
    out.write_all(&mode.to_be_bytes())
}

fn walk<W: Write>(i: u8, root: &Path, rel: &Path, skip_cache: bool, out: &mut W) -> io::Result<()> {
    let full = root.join(rel);
    let meta = fs::symlink_metadata(&full)?;
    let mode = meta.permissions().mode() & 0o7777;
    if meta.is_dir() {
        header(out, b'D', i, rel, mode)?;
        if skip_cache && (rel == Path::new("cache") || rel == Path::new("code_cache")) {
            return Ok(());
        }
        for entry in fs::read_dir(&full)? {
            let name = entry?.file_name();
            if rel.as_os_str().is_empty() && name == STAGE {
                continue;
            }
            walk(i, root, &rel.join(name), skip_cache, out)?;
        }
    } else if meta.is_file() {
        header(out, b'F', i, rel, mode)?;
        out.write_all(&meta.len().to_be_bytes())?;
        let copied = io::copy(&mut File::open(&full)?.take(meta.len()), out)?;
        if copied != meta.len() {
            return Err(bad("file changed during backup"));
        }
    }
    Ok(())
}

fn array<const N: usize, R: Read>(r: &mut R) -> io::Result<[u8; N]> {
    let mut b = [0u8; N];
    r.read_exact(&mut b)?;
    Ok(b)
}

fn safe(rel: &Path) -> bool {
    rel.components().all(|c| matches!(c, Component::Normal(_))) && !rel.starts_with(STAGE)
}

fn remove(p: &Path) -> io::Result<()> {
    match fs::symlink_metadata(p) {
        Ok(m) if m.is_dir() => fs::remove_dir_all(p),
        Ok(_) => fs::remove_file(p),
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(()),
        Err(e) => Err(e),
    }
}

/// Extracts into a staging dir inside each root and swaps only after the whole
/// stream arrived, so a truncated backup leaves the old data untouched.
/// `fix` sets owner and label on every created path.
pub fn unpack<R: Read>(
    roots: &[PathBuf],
    input: &mut R,
    fix: &dyn Fn(usize, &Path, &Path) -> io::Result<()>,
) -> io::Result<()> {
    let result = stage(roots, input, fix);
    let seen = match result {
        Ok(seen) => seen,
        Err(e) => {
            for root in roots {
                let _ = remove(&root.join(STAGE));
            }
            return Err(e);
        }
    };
    for (root, seen) in roots.iter().zip(seen) {
        if !seen {
            continue;
        }
        let staged = root.join(STAGE);
        for entry in fs::read_dir(root)? {
            let entry = entry?;
            if entry.file_name() != STAGE && !entry.file_type()?.is_symlink() {
                remove(&entry.path())?;
            }
        }
        for entry in fs::read_dir(&staged)? {
            let entry = entry?;
            fs::rename(entry.path(), root.join(entry.file_name()))?;
        }
        fs::remove_dir(&staged)?;
    }
    Ok(())
}

fn stage<R: Read>(
    roots: &[PathBuf],
    input: &mut R,
    fix: &dyn Fn(usize, &Path, &Path) -> io::Result<()>,
) -> io::Result<Vec<bool>> {
    let mut seen = vec![false; roots.len()];
    loop {
        let [kind] = array::<1, _>(input)?;
        if kind == b'E' {
            return Ok(seen);
        }
        let [i] = array::<1, _>(input)?;
        let i = i as usize;
        let root = roots.get(i).ok_or_else(|| bad("bad root"))?;
        let mut path = vec![0u8; u16::from_be_bytes(array(input)?) as usize];
        input.read_exact(&mut path)?;
        let rel = PathBuf::from(String::from_utf8(path).map_err(|_| bad("bad path"))?);
        if !safe(&rel) {
            return Err(bad("unsafe path"));
        }
        let mode = u32::from_be_bytes(array(input)?);
        let staged = root.join(STAGE);
        if !seen[i] {
            if !root.is_dir() {
                return Err(bad("app data dir missing, install the app first"));
            }
            remove(&staged)?;
            fs::create_dir(&staged)?;
            fix(i, &rel, &staged)?;
            seen[i] = true;
        }
        let target = staged.join(&rel);
        match kind {
            b'D' => {
                if !rel.as_os_str().is_empty() {
                    fs::create_dir(&target)?;
                    fix(i, &rel, &target)?;
                    // after chown, which would clear setgid
                    fs::set_permissions(&target, Permissions::from_mode(mode & 0o2777))?;
                }
            }
            b'F' => {
                let size = u64::from_be_bytes(array(input)?);
                let mut f = OpenOptions::new().write(true).create_new(true).open(&target)?;
                if io::copy(&mut input.take(size), &mut f)? != size {
                    return Err(bad("truncated file"));
                }
                fix(i, &rel, &target)?;
                fs::set_permissions(&target, Permissions::from_mode(mode & 0o777))?;
            }
            _ => return Err(bad("bad entry")),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn tmp(name: &str) -> PathBuf {
        let d = std::env::temp_dir().join(format!("revault-{}-{}", name, std::process::id()));
        let _ = fs::remove_dir_all(&d);
        fs::create_dir_all(&d).unwrap();
        d
    }

    fn no_fix(_: usize, _: &Path, _: &Path) -> io::Result<()> {
        Ok(())
    }

    #[test]
    fn roundtrip_replaces_old_data() {
        let (a, b) = (tmp("src"), tmp("dst"));
        fs::create_dir(a.join("files")).unwrap();
        fs::write(a.join("files/x"), b"hello").unwrap();
        fs::write(b.join("old"), b"old").unwrap();
        let mut buf = Vec::new();
        pack(&[a], 1, false, &mut buf).unwrap();
        unpack(&[b.clone()], &mut &buf[..], &no_fix).unwrap();
        assert_eq!(fs::read(b.join("files/x")).unwrap(), b"hello");
        assert!(!b.join("old").exists() && !b.join(STAGE).exists());
    }

    #[test]
    fn truncated_stream_keeps_old_data() {
        let (a, b) = (tmp("tsrc"), tmp("tdst"));
        fs::write(a.join("new"), b"new").unwrap();
        fs::write(b.join("old"), b"old").unwrap();
        let mut buf = Vec::new();
        pack(&[a], 1, false, &mut buf).unwrap();
        buf.pop();
        assert!(unpack(&[b.clone()], &mut &buf[..], &no_fix).is_err());
        assert!(b.join("old").exists() && !b.join(STAGE).exists());
    }

    #[test]
    fn skip_cache_and_mask() {
        let (a, b, c) = (tmp("csrc"), tmp("cother"), tmp("cdst"));
        fs::create_dir(a.join("cache")).unwrap();
        fs::write(a.join("cache/junk"), b"x").unwrap();
        fs::write(b.join("unselected"), b"x").unwrap();
        let mut buf = Vec::new();
        pack(&[a, b], 1, true, &mut buf).unwrap();
        let other = tmp("cdst2");
        unpack(&[c.clone(), other.clone()], &mut &buf[..], &no_fix).unwrap();
        assert!(c.join("cache").is_dir() && !c.join("cache/junk").exists());
        assert!(!other.join("unselected").exists());
    }

    #[test]
    fn rejects_path_escape() {
        let b = tmp("esc");
        let mut buf = Vec::new();
        header(&mut buf, b'F', 0, Path::new("../evil"), 0o600).unwrap();
        buf.extend_from_slice(&0u64.to_be_bytes());
        buf.push(b'E');
        assert!(unpack(&[b], &mut &buf[..], &no_fix).is_err());
    }
}
