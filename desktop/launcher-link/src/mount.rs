use crate::{phone::Device, state::State};
use anyhow::{Context, Result};
use ssh2::{FileStat, OpenFlags, OpenType, RenameFlags, Sftp};
use std::{
    ffi::c_void,
    io::{Read, Seek, SeekFrom, Write},
    path::{Path, PathBuf},
    sync::{Arc, Mutex, Weak, mpsc},
    time::{Duration, Instant},
};
use windows::Win32::Foundation::{
    STATUS_ACCESS_DENIED, STATUS_DEVICE_NOT_CONNECTED, STATUS_DIRECTORY_NOT_EMPTY,
    STATUS_INVALID_PARAMETER, STATUS_NOT_A_DIRECTORY, STATUS_OBJECT_NAME_COLLISION,
    STATUS_OBJECT_NAME_NOT_FOUND, STATUS_UNSUCCESSFUL,
};
use winfsp::{
    FspError, U16CStr,
    filesystem::{
        DirBuffer, DirInfo, DirMarker, FileInfo, FileSecurity, FileSystemContext, OpenFileInfo,
        VolumeInfo, WideNameInfo,
    },
    host::{FileSystemHost, VolumeParams},
};
use winfsp_sys::{FILE_ACCESS_RIGHTS, FILE_FLAGS_AND_ATTRIBUTES};

pub struct Mounted {
    pub device: String,
    pub lease: String,
    pub project: String,
    epoch: String,
    pairing: Device,
    stop: Option<mpsc::Sender<()>>,
    thread: Option<std::thread::JoinHandle<()>>,
}

impl Mounted {
    pub fn new(
        state: &Arc<State>,
        device: Device,
        project: String,
        epoch: String,
        lease: String,
        path: &Path,
    ) -> Result<Self> {
        let (stop, wait) = mpsc::channel();
        let (ready, result) = mpsc::channel();
        let path = PathBuf::from(path.to_string_lossy().trim_start_matches(r"\\?\"));
        let sftp = Mutex::new(Some((
            state.sftp(&device, &project, &lease)?,
            Instant::now(),
        )));
        let fs = RemoteFs {
            state: Arc::downgrade(state),
            device: device.clone(),
            project: project.clone(),
            lease: lease.clone(),
            sftp,
        };
        let thread = std::thread::spawn(move || {
            let started = (|| -> Result<_> {
                load_runtime()?;
                winfsp::winfsp_init()
                    .map_err(|e| anyhow::anyhow!("{e:?}"))
                    .context("WinFsp runtime is missing or unavailable")?;
                let mut params = VolumeParams::new();
                params
                    .sector_size(4096)
                    .sectors_per_allocation_unit(1)
                    .case_sensitive_search(true)
                    .case_preserved_names(true);
                let mut host = FileSystemHost::<RemoteFs>::new(params, fs)?;
                host.mount(&path)?;
                host.start()?;
                Ok(host)
            })();
            match started {
                Ok(mut host) => {
                    let _ = ready.send(Ok(()));
                    let _ = wait.recv();
                    host.stop();
                    host.unmount();
                }
                Err(error) => {
                    let _ = ready.send(Err(error));
                }
            }
        });
        result.recv()??;
        Ok(Self {
            device: device.id.clone(),
            lease,
            project,
            epoch,
            pairing: device,
            stop: Some(stop),
            thread: Some(thread),
        })
    }

    pub fn matches(&self, device: &Device, project: &str, epoch: Option<&str>) -> bool {
        self.project == project
            && Some(self.epoch.as_str()) == epoch
            && self.pairing.same_pairing(device)
    }
}

impl Drop for Mounted {
    fn drop(&mut self) {
        if let Some(stop) = self.stop.take() {
            let _ = stop.send(());
        }
        if let Some(thread) = self.thread.take() {
            let _ = thread.join();
        }
    }
}

struct RemoteFs {
    state: Weak<State>,
    device: Device,
    project: String,
    lease: String,
    sftp: Mutex<Option<(Sftp, Instant)>>,
}

fn load_runtime() -> Result<()> {
    use std::os::windows::ffi::OsStrExt;
    use windows::{
        Win32::System::LibraryLoader::{
            LOAD_LIBRARY_SEARCH_DLL_LOAD_DIR, LOAD_LIBRARY_SEARCH_SYSTEM32, LoadLibraryExW,
        },
        core::PCWSTR,
    };
    use winreg::{RegKey, enums::HKEY_LOCAL_MACHINE};
    let machine = RegKey::predef(HKEY_LOCAL_MACHINE);
    let install: String = machine
        .open_subkey(r"SOFTWARE\WOW6432Node\WinFsp")
        .or_else(|_| machine.open_subkey(r"SOFTWARE\WinFsp"))
        .and_then(|key| key.get_value("InstallDir"))
        .context("Install the WinFsp runtime before opening a workspace")?;
    let dll = if cfg!(target_arch = "aarch64") {
        "winfsp-a64.dll"
    } else {
        "winfsp-x64.dll"
    };
    let path = Path::new(&install).join("bin").join(dll);
    let path: Vec<_> = path.as_os_str().encode_wide().chain([0]).collect();
    unsafe {
        LoadLibraryExW(
            PCWSTR(path.as_ptr()),
            None,
            LOAD_LIBRARY_SEARCH_DLL_LOAD_DIR | LOAD_LIBRARY_SEARCH_SYSTEM32,
        )
    }
    .context("Could not load the installed WinFsp DLL")?;
    Ok(())
}

struct Handle {
    path: Mutex<PathBuf>,
    directory: bool,
    listing: DirBuffer,
}

impl RemoteFs {
    fn with_sftp<T>(
        &self,
        action: impl FnOnce(&Sftp) -> Result<T, ssh2::Error>,
    ) -> winfsp::Result<T> {
        let mut guard = self.sftp.lock().unwrap();
        if guard
            .as_ref()
            .is_none_or(|(_, time)| time.elapsed() > Duration::from_secs(25))
        {
            let state = self
                .state
                .upgrade()
                .ok_or_else(|| FspError::from(STATUS_DEVICE_NOT_CONNECTED))?;
            *guard = None;
            let sftp = state
                .sftp(&self.device, &self.project, &self.lease)
                .map_err(|error| {
                    state.log(&format!("SFTP unavailable: {error:#}"));
                    FspError::from(STATUS_DEVICE_NOT_CONNECTED)
                })?;
            *guard = Some((sftp, Instant::now()));
        }
        let (sftp, time) = guard.as_mut().unwrap();
        let result = action(sftp);
        *time = Instant::now();
        match result {
            Ok(value) => Ok(value),
            Err(error) => {
                let status = map_error(&error);
                if matches!(error.code(), ssh2::ErrorCode::Session(_)) {
                    *guard = None;
                }
                Err(status)
            }
        }
    }
}

fn map_error(error: &ssh2::Error) -> FspError {
    use ssh2::ErrorCode::SFTP;
    match error.code() {
        SFTP(2 | 10) => STATUS_OBJECT_NAME_NOT_FOUND,
        SFTP(3) => STATUS_ACCESS_DENIED,
        SFTP(11) => STATUS_OBJECT_NAME_COLLISION,
        SFTP(18) => STATUS_DIRECTORY_NOT_EMPTY,
        SFTP(19) => STATUS_NOT_A_DIRECTORY,
        ssh2::ErrorCode::Session(_) => STATUS_DEVICE_NOT_CONNECTED,
        _ => STATUS_UNSUCCESSFUL,
    }
    .into()
}

fn remote_name(name: &U16CStr) -> winfsp::Result<PathBuf> {
    let name = name
        .to_string()
        .map_err(|_| FspError::from(STATUS_INVALID_PARAMETER))?;
    if !name.starts_with('\\')
        || name[1..]
            .split('\\')
            .any(|s| matches!(s, "." | "..") || s.contains([':', '/']))
    {
        return Err(STATUS_INVALID_PARAMETER.into());
    }
    Ok(PathBuf::from(name.replace('\\', "/")))
}

fn info(stat: FileStat) -> FileInfo {
    let file_size = stat.size.unwrap_or(0);
    let time = |seconds: Option<u64>| {
        seconds
            .unwrap_or(0)
            .saturating_add(11_644_473_600)
            .saturating_mul(10_000_000)
    };
    FileInfo {
        file_attributes: if stat.is_dir() { 16 } else { 128 },
        allocation_size: file_size.div_ceil(4096) * 4096,
        file_size,
        creation_time: time(stat.mtime),
        last_write_time: time(stat.mtime),
        last_access_time: time(stat.atime),
        change_time: time(stat.mtime),
        ..FileInfo::default()
    }
}

impl FileSystemContext for RemoteFs {
    type FileContext = Handle;

    fn get_security_by_name(
        &self,
        name: &U16CStr,
        _descriptor: Option<&mut [c_void]>,
        _resolve: impl FnOnce(&U16CStr) -> Option<FileSecurity>,
    ) -> winfsp::Result<FileSecurity> {
        let path = remote_name(name)?;
        let stat = self.with_sftp(|sftp| sftp.stat(&path))?;
        Ok(FileSecurity {
            reparse: false,
            sz_security_descriptor: 0,
            attributes: info(stat).file_attributes,
        })
    }

    fn open(
        &self,
        name: &U16CStr,
        _options: u32,
        _access: FILE_ACCESS_RIGHTS,
        out: &mut OpenFileInfo,
    ) -> winfsp::Result<Handle> {
        let path = remote_name(name)?;
        let stat = self.with_sftp(|sftp| sftp.stat(&path))?;
        let directory = stat.is_dir();
        *out.as_mut() = info(stat);
        Ok(Handle {
            path: Mutex::new(path),
            directory,
            listing: DirBuffer::new(),
        })
    }

    fn close(&self, _handle: Handle) {}

    fn create(
        &self,
        name: &U16CStr,
        options: u32,
        _access: FILE_ACCESS_RIGHTS,
        _attributes: FILE_FLAGS_AND_ATTRIBUTES,
        _descriptor: Option<&[c_void]>,
        _allocation: u64,
        _extra: Option<&[u8]>,
        reparse: bool,
        out: &mut OpenFileInfo,
    ) -> winfsp::Result<Handle> {
        if reparse {
            return Err(STATUS_ACCESS_DENIED.into());
        }
        let path = remote_name(name)?;
        let directory = options & 1 != 0;
        let stat = self.with_sftp(|sftp| {
            if directory {
                sftp.mkdir(&path, 0o700)?;
            } else {
                sftp.open_mode(
                    &path,
                    OpenFlags::WRITE | OpenFlags::CREATE | OpenFlags::EXCLUSIVE,
                    0o600,
                    OpenType::File,
                )?
                .close()?;
            }
            sftp.stat(&path)
        })?;
        *out.as_mut() = info(stat);
        Ok(Handle {
            path: Mutex::new(path),
            directory,
            listing: DirBuffer::new(),
        })
    }

    fn get_file_info(&self, handle: &Handle, out: &mut FileInfo) -> winfsp::Result<()> {
        let path = handle.path.lock().unwrap();
        *out = info(self.with_sftp(|sftp| sftp.stat(&*path))?);
        Ok(())
    }

    fn get_volume_info(&self, out: &mut VolumeInfo) -> winfsp::Result<()> {
        out.total_size = 512 * 1024 * 1024;
        out.free_size = 256 * 1024 * 1024;
        out.set_volume_label("Launcher Link");
        Ok(())
    }

    fn read_directory(
        &self,
        handle: &Handle,
        _pattern: Option<&U16CStr>,
        marker: DirMarker,
        out: &mut [u8],
    ) -> winfsp::Result<u32> {
        if let Ok(buffer) = handle.listing.acquire(marker.is_none(), None) {
            let path = handle.path.lock().unwrap();
            for (child, stat) in self.with_sftp(|sftp| sftp.readdir(&*path))? {
                let Some(name) = child.file_name() else {
                    continue;
                };
                let mut item = DirInfo::<255>::new();
                item.set_name(name)?;
                *item.file_info_mut() = info(stat);
                buffer.write(&mut item)?;
            }
        }
        Ok(handle.listing.read(marker, out))
    }

    fn rename(
        &self,
        handle: &Handle,
        _from: &U16CStr,
        to: &U16CStr,
        replace: bool,
    ) -> winfsp::Result<()> {
        let destination = remote_name(to)?;
        let mut path = handle.path.lock().unwrap();
        if replace && !handle.directory {
            // SFTP v3 drops the overwrite flag. Keep editor saves atomic on the phone.
            let state = self
                .state
                .upgrade()
                .ok_or_else(|| FspError::from(STATUS_DEVICE_NOT_CONNECTED))?;
            let relative = |p: &Path| {
                p.to_string_lossy()
                    .replace('\\', "/")
                    .trim_start_matches('/')
                    .to_owned()
            };
            let outcome = state.rpc(&self.device.id, "workspace.replaceFile", &serde_json::json!({
                "projectId": self.project, "lease": self.lease, "from": relative(&path), "to": relative(&destination)
            })).map_err(|_| FspError::from(STATUS_DEVICE_NOT_CONNECTED))?;
            if outcome["result"]["replaced"] != true {
                state.log(&format!("File replace failed: {}", outcome["error"]));
                return Err(STATUS_UNSUCCESSFUL.into());
            }
        } else {
            self.with_sftp(|sftp| sftp.rename(&path, &destination, Some(RenameFlags::empty())))?;
        }
        *path = destination;
        Ok(())
    }

    fn set_delete(&self, handle: &Handle, _name: &U16CStr, delete: bool) -> winfsp::Result<()> {
        if delete && handle.directory {
            let path = handle.path.lock().unwrap();
            if !self.with_sftp(|sftp| sftp.readdir(&*path))?.is_empty() {
                return Err(STATUS_DIRECTORY_NOT_EMPTY.into());
            }
        }
        Ok(())
    }

    fn cleanup(&self, handle: &Handle, _name: Option<&U16CStr>, flags: u32) {
        if flags & 1 == 0 {
            return;
        }
        let path = handle.path.lock().unwrap();
        let _ = self.with_sftp(|sftp| {
            if handle.directory {
                sftp.rmdir(&path)
            } else {
                sftp.unlink(&path)
            }
        });
    }

    fn flush(&self, handle: Option<&Handle>, out: &mut FileInfo) -> winfsp::Result<()> {
        if let Some(handle) = handle {
            self.get_file_info(handle, out)?;
        }
        Ok(())
    }

    fn overwrite(
        &self,
        handle: &Handle,
        _attributes: FILE_FLAGS_AND_ATTRIBUTES,
        _replace: bool,
        _allocation: u64,
        _extra: Option<&[u8]>,
        out: &mut FileInfo,
    ) -> winfsp::Result<()> {
        self.set_file_size(handle, 0, false, out)
    }

    fn set_basic_info(
        &self,
        handle: &Handle,
        _attributes: u32,
        _creation: u64,
        _access: u64,
        _write: u64,
        _change: u64,
        out: &mut FileInfo,
    ) -> winfsp::Result<()> {
        self.get_file_info(handle, out)
    }

    fn set_file_size(
        &self,
        handle: &Handle,
        size: u64,
        allocation: bool,
        out: &mut FileInfo,
    ) -> winfsp::Result<()> {
        let path = handle.path.lock().unwrap();
        *out = info(self.with_sftp(|sftp| {
            if !allocation || size < sftp.stat(&*path)?.size.unwrap_or(0) {
                sftp.setstat(
                    &path,
                    FileStat {
                        size: Some(size),
                        uid: None,
                        gid: None,
                        perm: None,
                        atime: None,
                        mtime: None,
                    },
                )?;
            }
            sftp.stat(&*path)
        })?);
        Ok(())
    }

    fn read(&self, handle: &Handle, data: &mut [u8], offset: u64) -> winfsp::Result<u32> {
        let path = handle.path.lock().unwrap();
        self.with_sftp(|sftp| {
            let mut file = sftp.open(&*path)?;
            file.seek(SeekFrom::Start(offset))
                .map_err(|_| ssh2::Error::from_errno(ssh2::ErrorCode::Session(-1)))?;
            file.read(data)
                .map(|n| n as u32)
                .map_err(|_| ssh2::Error::from_errno(ssh2::ErrorCode::Session(-1)))
        })
    }

    fn write(
        &self,
        handle: &Handle,
        data: &[u8],
        offset: u64,
        append: bool,
        constrained: bool,
        out: &mut FileInfo,
    ) -> winfsp::Result<u32> {
        let path = handle.path.lock().unwrap();
        let (stat, length) = self.with_sftp(|sftp| {
            let size = sftp.stat(&*path)?.size.unwrap_or(0);
            let offset = if append { size } else { offset };
            let length = if constrained {
                data.len().min(size.saturating_sub(offset) as usize)
            } else {
                data.len()
            };
            let mut file = sftp.open_mode(&*path, OpenFlags::WRITE, 0, OpenType::File)?;
            file.seek(SeekFrom::Start(offset))
                .and_then(|_| file.write_all(&data[..length]))
                .map_err(|_| ssh2::Error::from_errno(ssh2::ErrorCode::Session(-1)))?;
            file.close()?;
            Ok((sftp.stat(&*path)?, length))
        })?;
        *out = info(stat);
        Ok(length as u32)
    }
}
