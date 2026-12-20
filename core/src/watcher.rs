#[cfg(target_os = "linux")]
use std::collections::HashSet;
#[cfg(target_os = "linux")]
use std::path::Path;
use std::path::PathBuf;
use std::sync::Arc;
#[cfg(target_os = "linux")]
use std::sync::Mutex;
#[cfg(target_os = "linux")]
use std::time::{Duration, Instant};
use tokio::sync::mpsc;
#[cfg(target_os = "linux")]
use walkdir::WalkDir;

#[cfg(target_os = "linux")]
use crate::{STAGE_DIR_NAME, TMP_PREFIX, TRASH_DIR_NAME};

/// Zero-dependency recursive Linux `inotify` filesystem watcher with debouncing.
/// Fires a notification on `tx` within ~400ms of any real file change inside any watched root.
pub fn spawn_folder_watcher(
    roots_provider: Arc<dyn Fn() -> Vec<PathBuf> + Send + Sync>,
    tx: mpsc::UnboundedSender<()>,
) {
    #[cfg(target_os = "linux")]
    std::thread::spawn(move || {
        run_inotify_loop(roots_provider, tx);
    });

    #[cfg(not(target_os = "linux"))]
    {
        let _ = (roots_provider, tx);
    }
}

#[cfg(target_os = "linux")]
fn should_skip_dir(path: &Path) -> bool {
    path.file_name()
        .and_then(|n| n.to_str())
        .map(|s| s == TRASH_DIR_NAME || s == STAGE_DIR_NAME || s.starts_with(TMP_PREFIX))
        .unwrap_or(false)
}

#[cfg(target_os = "linux")]
fn run_inotify_loop(
    roots_provider: Arc<dyn Fn() -> Vec<PathBuf> + Send + Sync>,
    tx: mpsc::UnboundedSender<()>,
) {
    use std::ffi::CString;
    use std::os::unix::ffi::OsStrExt;

    let fd = unsafe { libc::inotify_init1(libc::IN_NONBLOCK | libc::IN_CLOEXEC) };
    if fd < 0 {
        tracing::warn!("inotify_init1 failed; falling back to periodic folder scan");
        return;
    }

    let watched_dirs: Arc<Mutex<HashSet<PathBuf>>> = Arc::new(Mutex::new(HashSet::new()));
    let mask = libc::IN_CLOSE_WRITE
        | libc::IN_MOVED_TO
        | libc::IN_MOVED_FROM
        | libc::IN_DELETE
        | libc::IN_CREATE;

    let add_watches = |roots: &[PathBuf], watched: &Arc<Mutex<HashSet<PathBuf>>>| {
        let mut set = watched.lock().unwrap();
        for root in roots {
            if !root.exists() {
                continue;
            }
            for entry in WalkDir::new(root)
                .follow_links(false)
                .into_iter()
                .filter_entry(|e| !should_skip_dir(e.path()))
                .flatten()
            {
                if !entry.file_type().is_dir() {
                    continue;
                }
                let p = entry.path().to_path_buf();
                if set.contains(&p) {
                    continue;
                }
                if let Ok(cpath) = CString::new(p.as_os_str().as_bytes()) {
                    let wd = unsafe { libc::inotify_add_watch(fd, cpath.as_ptr(), mask) };
                    if wd >= 0 {
                        set.insert(p);
                    }
                }
            }
        }
    };

    let mut last_refresh = Instant::now() - Duration::from_secs(60);
    let mut dirty_since: Option<Instant> = None;
    let mut buf = vec![0u8; 16 * 1024];

    loop {
        if last_refresh.elapsed() >= Duration::from_secs(5) {
            let roots = roots_provider();
            add_watches(&roots, &watched_dirs);
            last_refresh = Instant::now();
        }

        let mut pfd = libc::pollfd {
            fd,
            events: libc::POLLIN,
            revents: 0,
        };
        let ret = unsafe { libc::poll(&mut pfd, 1, 200) };

        if ret > 0 && (pfd.revents & libc::POLLIN) != 0 {
            let n = unsafe { libc::read(fd, buf.as_mut_ptr() as *mut libc::c_void, buf.len()) };
            if n > 0 {
                let mut offset = 0usize;
                let n = n as usize;
                let mut saw_real_change = false;
                let mut saw_new_dir = false;
                while offset + std::mem::size_of::<libc::inotify_event>() <= n {
                    let ev = unsafe {
                        &*(buf.as_ptr().add(offset) as *const libc::inotify_event)
                    };
                    let name_len = ev.len as usize;
                    let name_start = offset + std::mem::size_of::<libc::inotify_event>();
                    let name_end = (name_start + name_len).min(n);
                    let name = if name_len > 0 {
                        let slice = &buf[name_start..name_end];
                        let nul = slice.iter().position(|&b| b == 0).unwrap_or(slice.len());
                        String::from_utf8_lossy(&slice[..nul]).into_owned()
                    } else {
                        String::new()
                    };

                    let ignored_name = name == TRASH_DIR_NAME
                        || name == STAGE_DIR_NAME
                        || name.starts_with(TMP_PREFIX);
                    if !ignored_name {
                        if (ev.mask & libc::IN_ISDIR) != 0 && (ev.mask & libc::IN_CREATE) != 0 {
                            saw_new_dir = true;
                        }
                        saw_real_change = true;
                    }
                    offset = name_end;
                }
                if saw_new_dir {
                    let roots = roots_provider();
                    add_watches(&roots, &watched_dirs);
                }
                if saw_real_change {
                    dirty_since = Some(Instant::now());
                }
            }
        }

        // Debounce 400ms after last write before signaling daemon to rescan & push
        if let Some(since) = dirty_since {
            if since.elapsed() >= Duration::from_millis(400) {
                dirty_since = None;
                if tx.send(()).is_err() {
                    break;
                }
            }
        }
    }

    unsafe {
        libc::close(fd);
    }
}
