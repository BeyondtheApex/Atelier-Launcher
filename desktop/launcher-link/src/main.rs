mod mount;
mod phone;
mod state;
mod tray;

use anyhow::{Context, Result, bail, ensure};
use serde_json::{Value, json};
use std::{
    env, fs,
    io::{self, BufRead, BufReader, Write},
    os::windows::process::CommandExt,
    path::PathBuf,
    process::{Command, Stdio},
    sync::Arc,
    time::Duration,
};
use tokio::{
    io::{AsyncBufReadExt, AsyncWriteExt},
    net::windows::named_pipe::{ClientOptions, ServerOptions},
};

fn main() {
    if let Err(error) = run() {
        eprintln!("{error:#}");
        std::process::exit(1);
    }
}

fn data_dir() -> Result<PathBuf> {
    let path = PathBuf::from(env::var_os("LOCALAPPDATA").context("LOCALAPPDATA is unavailable")?)
        .join("LauncherLink");
    fs::create_dir_all(path.join("logs"))?;
    Ok(path)
}

fn pipe_name() -> Result<String> {
    use std::hash::{DefaultHasher, Hash, Hasher};
    use windows_sys::Win32::System::{
        RemoteDesktop::ProcessIdToSessionId, Threading::GetCurrentProcessId,
    };
    let mut session = 0;
    ensure!(
        unsafe { ProcessIdToSessionId(GetCurrentProcessId(), &mut session) } != 0,
        "Cannot determine Windows session"
    );
    let mut hash = DefaultHasher::new();
    data_dir()?.hash(&mut hash);
    Ok(format!(
        r"\\.\pipe\LauncherLink-v2-{session}-{:016x}",
        hash.finish()
    ))
}

fn run() -> Result<()> {
    match env::args().nth(1).as_deref() {
        None | Some("tray") => {
            let path = data_dir()?;
            let lock = fs::OpenOptions::new()
                .read(true)
                .write(true)
                .create(true)
                .truncate(false)
                .open(path.join("tray-v2.lock"))?;
            if !fs4::fs_std::FileExt::try_lock_exclusive(&lock)? {
                return Ok(());
            }
            let state = Arc::new(state::State::new(path)?);
            let runtime = tokio::runtime::Runtime::new()?;
            let pipe = pipe_name()?;
            let first = {
                let _runtime = runtime.enter();
                pipe_server(&pipe, true)?
            };
            runtime.spawn(serve(state.clone(), pipe, first));
            let result = tray::run(state.clone());
            drop(runtime);
            state.shutdown();
            drop(lock);
            result
        }
        Some("mcp") => mcp(),
        Some("pair") => {
            let device = serde_json::from_reader(BufReader::new(io::stdin().lock()))?;
            state::State::new(data_dir()?)?.pair(device)
        }
        Some("install-driver") => {
            let file = env::args_os()
                .nth(2)
                .context("Provide the bundled WinFsp MSI")?;
            ensure!(PathBuf::from(&file).is_file(), "WinFsp MSI is missing");
            let status = Command::new("msiexec.exe")
                .arg("/i")
                .arg(file)
                .args(["/passive", "/norestart"])
                .status()?;
            ensure!(
                matches!(status.code(), Some(0 | 3010)),
                "WinFsp installation returned {status}"
            );
            Ok(())
        }
        _ => bail!("Use tray, mcp, pair, or install-driver"),
    }
}

fn pipe_server(
    name: &str,
    first: bool,
) -> Result<tokio::net::windows::named_pipe::NamedPipeServer> {
    use windows_sys::Win32::{
        Foundation::LocalFree,
        Security::{
            Authorization::ConvertStringSecurityDescriptorToSecurityDescriptorW,
            SECURITY_ATTRIBUTES,
        },
    };
    let descriptor: Vec<u16> = "D:P(A;;GA;;;SY)(A;;GA;;;OW)"
        .encode_utf16()
        .chain([0])
        .collect();
    let mut pointer = std::ptr::null_mut();
    ensure!(
        unsafe {
            ConvertStringSecurityDescriptorToSecurityDescriptorW(
                descriptor.as_ptr(),
                1,
                &mut pointer,
                std::ptr::null_mut(),
            )
        } != 0,
        "Cannot construct named-pipe access control"
    );
    let mut attributes = SECURITY_ATTRIBUTES {
        nLength: size_of::<SECURITY_ATTRIBUTES>() as u32,
        lpSecurityDescriptor: pointer,
        bInheritHandle: 0,
    };
    let result = unsafe {
        ServerOptions::new()
            .first_pipe_instance(first)
            .reject_remote_clients(true)
            .create_with_security_attributes_raw(
                name,
                (&mut attributes as *mut SECURITY_ATTRIBUTES).cast(),
            )
    };
    unsafe { LocalFree(pointer) };
    Ok(result?)
}

async fn serve(
    state: Arc<state::State>,
    path: String,
    mut server: tokio::net::windows::named_pipe::NamedPipeServer,
) {
    loop {
        if let Err(error) = server.connect().await {
            state.log(&format!("Pipe connection failed: {error}"));
            return;
        }
        let next = match pipe_server(&path, false) {
            Ok(next) => next,
            Err(error) => {
                state.log(&format!("Pipe creation failed: {error}"));
                return;
            }
        };
        let mut client = std::mem::replace(&mut server, next);
        let state = state.clone();
        tokio::spawn(async move {
            let mut reader = tokio::io::BufReader::new(&mut client);
            let mut line = String::new();
            if !matches!(reader.read_line(&mut line).await, Ok(n) if n > 0 && n <= 9 * 1024 * 1024)
            {
                return;
            }
            let result = tokio::task::spawn_blocking(move || {
                let input = serde_json::from_str(&line)?;
                state.dispatch(&input)
            })
            .await;
            let output = match result {
                Ok(Ok(response)) => response,
                Ok(Err(error)) => json!({"error":"bridge_error","message":format!("{error:#}")}),
                Err(error) => json!({"error":"bridge_error","message":error.to_string()}),
            };
            if let Ok(mut bytes) = serde_json::to_vec(&output) {
                bytes.push(b'\n');
                let _ = client.write_all(&bytes).await;
            }
        });
    }
}

async fn bridge(request: &Value) -> Result<Value> {
    let name = pipe_name()?;
    let start = std::time::Instant::now();
    let mut launched = false;
    let mut client = loop {
        match ClientOptions::new().open(&name) {
            Ok(client) => break client,
            Err(error)
                if matches!(error.raw_os_error(), Some(2 | 231))
                    && start.elapsed() < Duration::from_secs(5) =>
            {
                if !launched && error.raw_os_error() == Some(2) {
                    Command::new(env::current_exe()?)
                        .arg("tray")
                        .stdin(Stdio::null())
                        .stdout(Stdio::null())
                        .stderr(Stdio::null())
                        .creation_flags(0x00000008 | 0x00000200)
                        .spawn()?;
                    launched = true;
                }
                tokio::time::sleep(Duration::from_millis(80)).await;
            }
            Err(error) => return Err(error).context("Cannot connect to the Launcher Link tray"),
        }
    };
    let mut data = serde_json::to_vec(request)?;
    data.push(b'\n');
    client.write_all(&data).await?;
    let mut response = String::new();
    let read = tokio::io::BufReader::new(client)
        .read_line(&mut response)
        .await?;
    ensure!(read > 0, "Launcher Link closed the request");
    Ok(serde_json::from_str(&response)?)
}

fn mcp() -> Result<()> {
    let runtime = tokio::runtime::Runtime::new()?;
    // A selection lives for this stdio connection only. Other agents cannot redirect its edits.
    let mut selection = json!({});
    let mut stdout = io::stdout().lock();
    for line in io::stdin().lock().lines() {
        let line = line?;
        let request: Value = match serde_json::from_str(&line) {
            Ok(request) => request,
            Err(_) => {
                writeln!(
                    stdout,
                    "{}",
                    json!({"jsonrpc":"2.0","id":null,"error":{"code":-32700,"message":"Parse error"}})
                )?;
                stdout.flush()?;
                continue;
            }
        };
        let Some(id) = request.get("id") else {
            continue;
        };
        let method = request["method"].as_str().unwrap_or_default();
        let params = &request["params"];
        let result = match method {
            "initialize" => {
                let version = params["protocolVersion"].as_str().unwrap_or_default();
                let version = if matches!(
                    version,
                    "2024-11-05" | "2025-03-26" | "2025-06-18" | "2025-11-25"
                ) {
                    version
                } else {
                    "2025-11-25"
                };
                json!({"protocolVersion":version,"capabilities":{"tools":{}},"serverInfo":{"name":"launcher-link","version":env!("CARGO_PKG_VERSION")}})
            }
            "ping" => json!({}),
            "tools/list" | "tools/call" => {
                let response = runtime.block_on(bridge(
                    &json!({"method":method,"params":params,"selection":selection}),
                ));
                match (method, response) {
                    ("tools/list", Ok(result)) if result.get("tools").is_some() => result,
                    ("tools/list", other) => {
                        let message = match other {
                            Ok(result) => result["message"]
                                .as_str()
                                .unwrap_or("Tool catalog unavailable")
                                .to_owned(),
                            Err(error) => format!("{error:#}"),
                        };
                        writeln!(
                            stdout,
                            "{}",
                            json!({"jsonrpc":"2.0","id":id,"error":{"code":-32603,"message":message}})
                        )?;
                        stdout.flush()?;
                        continue;
                    }
                    (_, Ok(mut result)) => {
                        if let Some(change) =
                            result.as_object_mut().and_then(|o| o.remove("selection"))
                            && let (Some(device), Some(project)) =
                                (change["device"].as_str(), change["project"].as_str())
                        {
                            selection[device] = json!(project);
                        }
                        tool_result(result)
                    }
                    (_, Err(error)) => {
                        tool_result(json!({"error":"bridge_error","message":format!("{error:#}")}))
                    }
                }
            }
            _ => {
                writeln!(
                    stdout,
                    "{}",
                    json!({"jsonrpc":"2.0","id":id,"error":{"code":-32601,"message":"Method not found"}})
                )?;
                stdout.flush()?;
                continue;
            }
        };
        writeln!(
            stdout,
            "{}",
            json!({"jsonrpc":"2.0","id":id,"result":result})
        )?;
        stdout.flush()?;
    }
    Ok(())
}

fn tool_result(mut reply: Value) -> Value {
    let image = reply.get_mut("image").map(Value::take);
    if let Some(object) = reply.as_object_mut() {
        object.remove("image");
    }
    let mut blocks = vec![json!({"type":"text","text":reply.to_string()})];
    if let Some(Value::String(data)) = image {
        blocks.push(json!({"type":"image","mimeType":"image/png","data":data}));
    }
    json!({"content":blocks,"structuredContent":reply,"isError":reply.get("error").is_some()})
}
