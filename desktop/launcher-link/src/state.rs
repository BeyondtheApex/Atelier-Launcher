use crate::{mount, phone};
use anyhow::{Context, Result, ensure};
use serde_json::{Value, json};
use ssh2::Session;
use std::{
    collections::{BTreeMap, BTreeSet},
    fs,
    io::Write,
    net::SocketAddr,
    path::{Path, PathBuf},
    sync::{
        Arc, Mutex,
        atomic::{AtomicU64, Ordering},
    },
    time::{Duration, SystemTime, UNIX_EPOCH},
};

static NEXT_WORKSPACE_REQUEST: AtomicU64 = AtomicU64::new(0);

pub struct State {
    pub folder: PathBuf,
    devices: Mutex<BTreeMap<String, phone::Device>>,
    seen: Mutex<phone::Addresses>,
    connections: Mutex<BTreeMap<String, (SocketAddr, Session)>>,
    mounts: Mutex<BTreeMap<PathBuf, mount::Mounted>>,
}

impl State {
    pub fn new(folder: PathBuf) -> Result<Self> {
        let state = Self {
            folder,
            devices: Mutex::default(),
            seen: Mutex::default(),
            connections: Mutex::default(),
            mounts: Mutex::default(),
        };
        state.reload()?;
        Ok(state)
    }

    fn reload(&self) -> Result<()> {
        let mut devices = self.devices.lock().unwrap();
        let mut fresh = BTreeMap::new();
        for entry in fs::read_dir(&self.folder)? {
            let entry = entry?;
            let path = entry.path();
            if path.extension().and_then(|s| s.to_str()) != Some("pair") {
                continue;
            }
            let device: phone::Device = serde_json::from_slice(&protect(&fs::read(path)?, false)?)?;
            let modified = entry.metadata()?.modified()?;
            let record = fresh
                .entry(device.fingerprint.clone())
                .or_insert_with(|| (modified, device.clone()));
            if (modified, &device.id) > (record.0, &record.1.id) {
                *record = (modified, device);
            }
        }
        *devices = fresh
            .into_values()
            .map(|(_, device)| (device.id.clone(), device))
            .collect();
        Ok(())
    }

    fn save(&self, device: &phone::Device) -> Result<()> {
        ensure!(
            device.id.len() == 36
                && device
                    .id
                    .bytes()
                    .all(|b| b.is_ascii_hexdigit() || b == b'-'),
            "Invalid device ID"
        );
        let file = self.folder.join(format!("{}.pair", device.id));
        fs::write(file, protect(&serde_json::to_vec(device)?, true)?)?;
        self.reload()
    }

    pub fn pair(&self, device: phone::Device) -> Result<()> {
        device.connect(Vec::new())?;
        self.save(&device)
    }

    pub fn search(&self) -> Result<()> {
        *self.seen.lock().unwrap() = phone::discover(Duration::from_secs(3))?;
        let ids: Vec<_> = self
            .devices
            .lock()
            .unwrap()
            .values()
            .filter(|d| !d.paused)
            .map(|d| d.id.clone())
            .collect();
        for id in ids {
            let _ = self.rpc(&id, "device.status", &json!({}));
        }
        Ok(())
    }

    pub fn rows(&self) -> Vec<(String, String, bool)> {
        let _ = self.reload();
        let devices = self.devices.lock().unwrap();
        let connections = self.connections.lock().unwrap();
        let seen = self.seen.lock().unwrap();
        let mut displayed = BTreeSet::new();
        let mut rows: Vec<_> = devices
            .values()
            .filter(|d| {
                seen.contains_key(&d.id)
                    || !seen
                        .values()
                        .any(|entry| entry.fingerprint.as_ref() == Some(&d.fingerprint))
            })
            .map(|d| {
                let mark = if d.paused {
                    "○"
                } else if connections.contains_key(&d.id) {
                    "✓"
                } else {
                    "·"
                };
                displayed.insert(d.fingerprint.as_str());
                (d.id.clone(), format!("{mark} {}", d.name), true)
            })
            .collect();
        rows.extend(
            seen.iter()
                .filter(|(id, entry)| {
                    if devices.contains_key(*id) {
                        return false;
                    }
                    entry
                        .fingerprint
                        .as_deref()
                        .is_none_or(|key| displayed.insert(key))
                })
                .map(|(id, entry)| (id.clone(), format!("+ {}", entry.name), false)),
        );
        rows
    }

    pub fn toggle(&self, id: &str) -> Result<()> {
        let mut device = self.device(id)?;
        let connected = self.connections.lock().unwrap().contains_key(id);
        device.paused = !device.paused && connected;
        if device.paused {
            // Keep RPC available until the phone has received the releases.
            let mut mounts = self.mounts.lock().unwrap();
            self.unmount_all(&mut mounts, Some(id));
            self.save(&device)?;
            self.connections.lock().unwrap().remove(id);
        } else {
            self.save(&device)?;
            let _ = self.rpc(id, "device.status", &json!({}))?;
        }
        Ok(())
    }

    fn unmount_all(&self, mounts: &mut BTreeMap<PathBuf, mount::Mounted>, device: Option<&str>) {
        let removed = mounts.extract_if(.., |_, mount| device.is_none_or(|id| mount.device == id));
        for (_, mounted) in removed {
            if let Err(error) = self.unmount(mounted) {
                self.log(&format!("Workspace release failed: {error:#}"));
            }
        }
    }

    pub fn shutdown(&self) {
        self.unmount_all(&mut self.mounts.lock().unwrap(), None);
    }

    fn unmount(&self, mounted: mount::Mounted) -> Result<Value> {
        let id = mounted.device.clone();
        let lease = mounted.lease.clone();
        let project = mounted.project.clone();
        // Stop WinFsp first so no callback can reopen SFTP after workspace.close.
        drop(mounted);
        self.rpc(
            &id,
            "workspace.close",
            &json!({"lease":lease,"projectId":project}),
        )
    }

    pub fn log(&self, message: &str) {
        let path = self.folder.join("logs").join("launcher-link.log");
        if fs::metadata(&path).is_ok_and(|file| file.len() > 1024 * 1024) {
            let _ = fs::rename(&path, self.folder.join("logs/launcher-link.previous.log"));
        }
        if let Ok(mut log) = fs::OpenOptions::new().append(true).create(true).open(path) {
            let _ = writeln!(log, "{:?} {message}", std::time::SystemTime::now());
        }
    }

    fn device(&self, id: &str) -> Result<phone::Device> {
        self.devices
            .lock()
            .unwrap()
            .get(id)
            .cloned()
            .context("device_not_paired")
    }

    fn target(&self, args: &Value) -> Result<String> {
        if let Some(id) = args["device"].as_str() {
            return Ok(self.device(id)?.id);
        }
        let devices = self.devices.lock().unwrap();
        let mut enabled = devices.values().filter(|d| !d.paused);
        let id = enabled
            .next()
            .context("No connected or enabled paired device")?
            .id
            .clone();
        ensure!(enabled.next().is_none(), "Select a device explicitly");
        Ok(id)
    }

    pub fn rpc(&self, id: &str, method: &str, args: &Value) -> Result<Value> {
        let device = self.device(id)?;
        ensure!(!device.paused, "device_paused");
        let recent = self
            .seen
            .lock()
            .unwrap()
            .get(id)
            .map(|entry| entry.addresses.clone())
            .unwrap_or_default();
        let mut connections = self.connections.lock().unwrap();
        let (address, session) = if let Some((address, session)) = connections.remove(id) {
            if session.channel_session().is_ok() {
                (address, session)
            } else {
                device.connect(vec![address])?
            }
        } else {
            device.connect(recent)?
        };
        let (address, session, result) = match phone::Device::rpc(&session, method, args) {
            Ok(result) => (address, session, result),
            Err(error)
                if matches!(
                    method,
                    "device.status"
                        | "projects.list"
                        | "projects.select"
                        | "workspace.validate"
                        | "tools.list"
                        | "files.read"
                        | "files.list"
                        | "preview.list"
                        | "preview.display"
                        | "preview.current"
                ) || (matches!(
                    method,
                    "workspace.prepare"
                        | "projects.create"
                        | "projects.copy"
                        | "preview.start"
                        | "preview.restart"
                        | "preview.stop"
                ) && args["requestId"].is_string()) =>
            {
                drop(session);
                let (address, session) = device
                    .connect(vec![address])
                    .with_context(|| format!("Reconnect after {method}: {error:#}"))?;
                let result = phone::Device::rpc(&session, method, args)?;
                (address, session, result)
            }
            Err(error) => return Err(error),
        };
        connections.insert(id.to_owned(), (address, session));
        Ok(result)
    }

    pub fn dispatch(self: &Arc<Self>, request: &Value) -> Result<Value> {
        self.reload()?;
        if request["method"] == "tools/list" {
            let mut reload = schema(
                "workspace.reload",
                "Hot reload changed project-relative Dart paths in the mounted JIT preview.",
                &["workspaceRoot", "device", "projectId"],
                &["workspaceRoot", "paths"],
            );
            reload["inputSchema"]["properties"]["paths"] = json!({"type":"array","minItems":1,"maxItems":128,"uniqueItems":true,"items":{"type":"string"}});
            let mut tools = vec![
                schema("device.list", "List paired phones", &[], &[]),
                schema(
                    "device.status",
                    "Check the phone connection, Runner and background launch settings",
                    &["device"],
                    &[],
                ),
                schema(
                    "projects.list",
                    "List projects shared by the phone and the selection in this MCP session",
                    &["device"],
                    &[],
                ),
                schema(
                    "projects.select",
                    "Select a shared project for this MCP session without changing the phone desktop",
                    &["device", "projectId"],
                    &["projectId"],
                ),
                schema(
                    "projects.create",
                    "Create and select an editable project from the starter. Reuse requestId for retries.",
                    &["device", "requestId", "name"],
                    &["requestId", "name"],
                ),
                schema(
                    "projects.copy",
                    "Copy a shared project and select the new editable copy. Use the same requestId on retry.",
                    &["device", "requestId", "name", "sourceProjectId"],
                    &["requestId", "name", "sourceProjectId"],
                ),
                schema(
                    "workspace.open",
                    "Select and mount a project in the Agent workspace. File saves write directly to the phone.",
                    &["workspaceRoot", "device", "projectId"],
                    &["workspaceRoot"],
                ),
                reload,
                schema(
                    "workspace.close",
                    "Unmount this project and close its SFTP connection.",
                    &["workspaceRoot", "device", "projectId"],
                    &["workspaceRoot"],
                ),
            ];
            let devices: Vec<_> = self
                .devices
                .lock()
                .unwrap()
                .values()
                .filter(|d| !d.paused)
                .map(|d| d.id.clone())
                .collect();
            for id in devices {
                if let Ok(reply) = self.rpc(&id, "tools.list", &json!({}))
                    && let Some(remote) = reply["result"].as_array()
                {
                    for mut tool in remote.iter().cloned() {
                        if tools
                            .iter()
                            .any(|existing| existing["name"] == tool["name"])
                        {
                            continue;
                        }
                        tool["inputSchema"]["properties"]["device"] = json!({"type":"string","description":"Paired phone ID from device.list"});
                        tool["inputSchema"]["properties"]["projectId"] = json!({"type":"string","description":"Shared project ID. Defaults to this MCP session’s selected project."});
                        tools.push(tool);
                    }
                }
            }
            return Ok(json!({"tools": tools}));
        }
        let method = request["params"]["name"]
            .as_str()
            .context("Missing tool name")?;
        let mut args = request["params"]
            .get("arguments")
            .cloned()
            .unwrap_or(json!({}));
        if method == "device.list" {
            return Ok(
                json!({"result":self.rows().into_iter().map(|(id,label,paired)|json!({"id":id,"label":label,"paired":paired})).collect::<Vec<_>>() }),
            );
        }
        let id = self.target(&args)?;
        ensure!(
            !matches!(
                method,
                "workspace.prepare"
                    | "workspace.sftp"
                    | "workspace.validate"
                    | "workspace.replaceFile"
                    | "tools.list"
            ),
            "Internal bridge method"
        );
        let selected = request["selection"].get(&id).and_then(Value::as_str);
        let arguments = args
            .as_object_mut()
            .context("Expected an arguments object")?;
        arguments.remove("device");
        if !matches!(
            method,
            "projects.list" | "projects.create" | "projects.copy" | "device.status"
        ) && !arguments.contains_key("projectId")
        {
            let Some(project) = selected else {
                return Ok(
                    json!({"error":"project_required","message":"Call projects.list and projects.select, or pass projectId."}),
                );
            };
            arguments.insert("projectId".into(), json!(project));
        }
        let mut reply = if matches!(
            method,
            "workspace.open" | "workspace.reload" | "workspace.close"
        ) {
            let root = args["workspaceRoot"]
                .as_str()
                .context("Pass an absolute workspaceRoot")?;
            self.workspace(&id, method, Path::new(root), &args)?
        } else {
            self.rpc(&id, method, &args)?
        };
        if method == "projects.list"
            && let Some(rows) = reply["result"].as_array_mut()
        {
            // The phone closes revoked tunnels immediately. Remove their local drive entries too.
            self.mounts.lock().unwrap().retain(|_, mount| {
                mount.device != id || rows.iter().any(|row| row["id"] == mount.project)
            });
            for row in rows {
                row["selected"] = json!(row["id"].as_str() == selected);
            }
        }
        if matches!(
            method,
            "projects.select" | "projects.create" | "projects.copy" | "workspace.open"
        ) && reply.get("error").is_none()
        {
            let key = if method == "workspace.open" {
                "project"
            } else {
                "id"
            };
            let project = reply["result"][key]
                .as_str()
                .context("Missing selected project")?
                .to_owned();
            reply["selection"] = json!({"device":id,"project":project});
        }
        Ok(reply)
    }

    fn workspace(
        self: &Arc<Self>,
        id: &str,
        method: &str,
        root: &Path,
        args: &Value,
    ) -> Result<Value> {
        ensure!(
            root.is_absolute() && root.is_dir(),
            "workspaceRoot must be an existing absolute directory"
        );
        let root = root.canonicalize()?;
        let base = root.join(".phone");
        if !base.exists() {
            fs::create_dir(&base)?;
        }
        ensure!(
            base.is_dir() && base.canonicalize()? == base,
            ".phone must be an ordinary directory inside the Agent workspace"
        );
        let project = args["projectId"].as_str().context("Missing projectId")?;
        ensure!(
            project.len() == 36 && project.bytes().all(|b| b.is_ascii_hexdigit() || b == b'-'),
            "Invalid project ID"
        );
        let name = format!("{id}-{project}");
        let path = base.join(&name);
        let mut mounts = self.mounts.lock().unwrap();
        if method == "workspace.close" {
            let mounted = mounts.remove(&path).context("Open this workspace first")?;
            return self.unmount(mounted);
        }
        let device = self.device(id)?;
        if let Some(mounted) = mounts.get(&path) {
            let check = self.rpc(
                id,
                "workspace.validate",
                &json!({"projectId":project,"lease":mounted.lease}),
            )?;
            if check["error"] == "project_not_shared" {
                mounts.remove(&path);
                return Ok(check);
            }
            if check.get("error").is_some() {
                return Ok(check);
            }
            if check["result"]["valid"] != true
                || !mounted.matches(&device, project, check["result"]["workspaceEpoch"].as_str())
            {
                mounts.remove(&path);
                if method == "workspace.reload" {
                    return Ok(
                        json!({"error":"workspace_expired","message":"The project changed. Open it again before reloading."}),
                    );
                }
            }
        }
        if method == "workspace.reload" {
            ensure!(mounts.contains_key(&path), "Open this workspace first");
            return self.reload_preview(id, project, &args["paths"]);
        }
        if !mounts.contains_key(&path) {
            ensure!(
                path.symlink_metadata().is_err(),
                "Workspace mount path already exists"
            );
            let elapsed = SystemTime::now().duration_since(UNIX_EPOCH)?.as_nanos();
            let sequence = NEXT_WORKSPACE_REQUEST.fetch_add(1, Ordering::Relaxed);
            let request_id = format!("{elapsed:x}-{:x}-{sequence:x}", std::process::id());
            let result = self.rpc(
                id,
                "workspace.prepare",
                &json!({"projectId":project,"requestId": request_id}),
            )?;
            if result.get("error").is_some() {
                return Ok(result);
            }
            let lease = result["result"]["lease"]
                .as_str()
                .context("Missing workspace lease")?;
            let epoch = result["result"]["workspaceEpoch"]
                .as_str()
                .context("Update Launcher Link on the phone")?;
            ensure!(
                result["result"]["project"] == project,
                "Phone returned a different project"
            );
            match mount::Mounted::new(
                self,
                device,
                project.to_owned(),
                epoch.to_owned(),
                lease.to_owned(),
                &path,
            ) {
                Ok(mounted) => {
                    mounts.insert(path.clone(), mounted);
                }
                Err(error) => {
                    let _ = self.rpc(
                        id,
                        "workspace.close",
                        &json!({"lease":lease,"projectId":project}),
                    );
                    return Err(error);
                }
            }
        }
        Ok(
            json!({"result":{"path":path.to_string_lossy().trim_start_matches(r"\\?\"),"relativePath":format!(".phone/{name}"),"mode":"live","project":project}}),
        )
    }

    pub fn sftp(&self, device: &phone::Device, project: &str, lease: &str) -> Result<ssh2::Sftp> {
        let reply = self.rpc(
            &device.id,
            "workspace.sftp",
            &json!({"lease":lease,"projectId":project}),
        )?;
        ensure!(
            reply.get("error").is_none(),
            "{}: {}",
            reply["error"],
            reply["message"]
        );
        let result = &reply["result"];
        let mut address = self
            .connections
            .lock()
            .unwrap()
            .get(&device.id)
            .context("device_unreachable")?
            .0;
        address.set_port(
            result["port"]
                .as_u64()
                .and_then(|p| u16::try_from(p).ok())
                .context("SFTP endpoint unavailable")?,
        );
        let session = phone::Device::authenticated_session(
            address,
            "workspace",
            result["secret"]
                .as_str()
                .context("Missing SFTP credential")?,
            result["fingerprint"]
                .as_str()
                .context("Missing runner SFTP identity")?,
        )?;
        session.set_timeout(10000);
        Ok(session.sftp()?)
    }

    fn reload_preview(&self, id: &str, project: &str, paths: &Value) -> Result<Value> {
        let paths = paths
            .as_array()
            .context("Pass project-relative Dart paths")?;
        ensure!((1..=128).contains(&paths.len()), "Pass 1 to 128 Dart paths");
        let current = self.rpc(id, "preview.current", &json!({"projectId":project}))?;
        if current.get("error").is_some() {
            return Ok(current);
        }
        let preview = &current["result"];
        if preview["session"].as_str().is_none() && !preview["instances"].is_array() {
            return Ok(json!({"error":"preview_unavailable"}));
        }
        let mut sources = serde_json::Map::new();
        for path in paths {
            let name = path
                .as_str()
                .filter(|name| name.ends_with(".dart"))
                .context("Pass project-relative Dart paths")?;
            let source = self.rpc(id, "files.read", &json!({"path": name,"projectId":project}))?;
            if source.get("error").is_some() {
                return Ok(source);
            }
            let revision = source["result"]["revision"]
                .as_str()
                .context("Missing source revision")?;
            if revision == "absent" {
                return Ok(
                    json!({"error":"restart_required", "message":"A deleted source requires restarting the preview", "path":name}),
                );
            }
            sources.insert(name.to_owned(), json!(revision));
        }
        if let Some(instances) = preview["instances"].as_array().filter(|list| list.len() > 1) {
            let mut replies = Vec::new();
            for instance in instances {
                let response = self.rpc(id, "preview.reload", &json!({
                    "projectId":project,"session":instance["session"],
                    "loadedRevision":instance["loadedRevision"],"sources":sources
                }))?;
                replies.push(json!({"target": instance["target"], "reply": response}));
            }
            return Ok(json!({"result":{"instances":replies}}));
        }
        self.rpc(id, "preview.reload", &json!({
            "projectId":project,"session":preview["session"],"loadedRevision":preview["loadedRevision"],"sources":sources
        }))
    }
}

fn schema(name: &str, description: &str, keys: &[&str], required: &[&str]) -> Value {
    let properties: BTreeMap<_, _> = keys
        .iter()
        .map(|key| (*key, json!({"type":"string"})))
        .collect();
    json!({"name":name,"description":description,"inputSchema":{"type":"object","properties":properties,"required":required,"additionalProperties":false}})
}

fn protect(bytes: &[u8], seal: bool) -> Result<Vec<u8>> {
    use windows_sys::Win32::{
        Foundation::LocalFree,
        Security::Cryptography::{
            CRYPT_INTEGER_BLOB, CRYPTPROTECT_UI_FORBIDDEN, CryptProtectData, CryptUnprotectData,
        },
    };
    let source = CRYPT_INTEGER_BLOB {
        cbData: bytes.len().try_into()?,
        pbData: bytes.as_ptr().cast_mut(),
    };
    let mut output = CRYPT_INTEGER_BLOB {
        cbData: 0,
        pbData: std::ptr::null_mut(),
    };
    let ok = unsafe {
        if seal {
            CryptProtectData(
                &source,
                std::ptr::null(),
                std::ptr::null(),
                std::ptr::null(),
                std::ptr::null(),
                CRYPTPROTECT_UI_FORBIDDEN,
                &mut output,
            )
        } else {
            CryptUnprotectData(
                &source,
                std::ptr::null_mut(),
                std::ptr::null(),
                std::ptr::null(),
                std::ptr::null(),
                CRYPTPROTECT_UI_FORBIDDEN,
                &mut output,
            )
        }
    };
    if ok == 0 {
        return Err(std::io::Error::last_os_error())
            .context("Windows could not access the paired credential");
    }
    let data =
        unsafe { std::slice::from_raw_parts(output.pbData, output.cbData as usize).to_vec() };
    unsafe { LocalFree(output.pbData.cast()) };
    Ok(data)
}
