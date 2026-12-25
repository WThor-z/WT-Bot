//! The desktop owns one hidden service. No command line secrets, no local
//! network listener. Closing its input asks the service to drain and shut down.
use anyhow::{Context, Result, bail, ensure};
use serde_json::{Value, json};
use std::{
    fs,
    io::{Read, Write},
    os::windows::process::CommandExt,
    path::{Path, PathBuf},
    process::{Child, Command, Stdio},
    ptr::{null, null_mut},
    sync::mpsc::{Receiver, RecvTimeoutError, SyncSender},
    time::{Duration, Instant, SystemTime},
};
use windows_sys::Win32::{
    Foundation::LocalFree,
    Security::Cryptography::{
        CRYPT_INTEGER_BLOB, CRYPTPROTECT_UI_FORBIDDEN, CryptProtectData, CryptUnprotectData,
    },
    System::Threading::CREATE_NO_WINDOW,
};
use wtbot_runtime::windows::check_file;
use zeroize::{Zeroize, Zeroizing};

pub type Secret = Zeroizing<String>;
pub enum Action {
    Start {
        invite: Secret,
        key: Secret,
        remember: bool,
    },
    Pair(bool),
    Stop,
}

#[derive(PartialEq, Clone, Default)]
pub struct Status {
    pub state: String,
    pub devices: usize,
    pub active: u64,
}
pub enum Event {
    Status(Status),
    Code(Secret, SystemTime),
    Error(String),
}

fn protect(bytes: &[u8], encrypt: bool) -> Result<Zeroizing<Vec<u8>>> {
    let input = CRYPT_INTEGER_BLOB {
        cbData: bytes.len().try_into()?,
        pbData: bytes.as_ptr().cast_mut(),
    };
    let mut output = CRYPT_INTEGER_BLOB::default();
    // SAFETY: DPAPI reads input during the call and allocates the output via LocalAlloc.
    unsafe {
        let ok = if encrypt {
            CryptProtectData(
                &input,
                null(),
                null(),
                null_mut(),
                null_mut(),
                CRYPTPROTECT_UI_FORBIDDEN,
                &mut output,
            )
        } else {
            CryptUnprotectData(
                &input,
                null_mut(),
                null(),
                null_mut(),
                null_mut(),
                CRYPTPROTECT_UI_FORBIDDEN,
                &mut output,
            )
        };
        ensure!(
            ok != 0 && !output.pbData.is_null(),
            "Windows 无法读取或保存密钥，请重新输入并取消勾选保存。"
        );
        let data = std::slice::from_raw_parts_mut(output.pbData, output.cbData as usize);
        let result = Zeroizing::new(data.to_vec());
        data.zeroize();
        LocalFree(output.pbData.cast());
        Ok(result)
    }
}

fn command(bin: &Path) -> Command {
    let mut c = Command::new(bin.join("wtbot-runtime.exe"));
    c.current_dir(bin)
        .creation_flags(CREATE_NO_WINDOW)
        .stdin(Stdio::piped())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .env_remove("WTBOT_TEST_FAUX")
        .env_remove("WTBOT_PI_MODEL")
        .env_remove("DEEPSEEK_API_KEY");
    c
}

struct Service(Child);
impl Drop for Service {
    fn drop(&mut self) {
        self.0.stdin.take();
        let end = Instant::now() + Duration::from_secs(30);
        while matches!(self.0.try_wait(), Ok(None)) && Instant::now() < end {
            std::thread::sleep(Duration::from_millis(80));
        }
        if !matches!(self.0.try_wait(), Ok(Some(_))) {
            let _ = self.0.kill();
            let _ = self.0.wait();
        }
    }
}
impl Service {
    fn start(bin: &Path, dir: &Path, invite: Secret, key: Secret, remember: bool) -> Result<Self> {
        let saved = dir.join("model.dpapi");
        let reuse = key.is_empty();
        let key = if reuse {
            ensure!(saved.is_file(), "请输入自己的 DeepSeek API Key。");
            check_file(&saved)?;
            let raw = protect(&fs::read(&saved)?, false)?;
            Secret::new(std::str::from_utf8(&raw)?.to_owned())
        } else {
            key
        };
        ensure!(
            !key.is_empty() && key.bytes().all(|b| b.is_ascii_graphic()),
            "请检查 API Key 格式。"
        );
        if !invite.is_empty() {
            let mut p = command(bin).args(["relay-enroll", "--replace"]).spawn()?;
            let written = p.stdin.take().unwrap().write_all(invite.as_bytes());
            let status = p.wait()?;
            ensure!(
                written.is_ok() && status.success(),
                "接入失败。请检查网络、邀请码有效期及是否已被使用。"
            );
        }
        ensure!(dir.join("relay.json").is_file(), "请先输入中继邀请码。");
        if remember && !reuse {
            let name = format!(".key-{}", uuid::Uuid::new_v4());
            let encrypted = protect(key.as_bytes(), true)?;
            wtbot_runtime::relay::save(dir, &name, &encrypted)?;
            let candidate = dir.join(name);
            if let Err(e) = wtbot_runtime::windows::replace(&candidate, &saved) {
                let _ = fs::remove_file(candidate);
                return Err(e.context("保存密钥失败"));
            }
        } else if !remember && saved.try_exists()? {
            fs::remove_file(&saved)?;
        }
        let child = command(bin)
            .arg("serve")
            .arg("--worker")
            .arg(bin.join("worker/dist/index.js"))
            .arg("--node")
            .arg(bin.join("node.exe"))
            .env("DEEPSEEK_API_KEY", key.as_str())
            .stdout(Stdio::piped())
            .spawn()?;
        Ok(Self(child))
    }
    fn rpc(&mut self, request: Value) -> Result<Value> {
        let body = serde_json::to_vec(&request)?;
        let stdin = self.0.stdin.as_mut().unwrap();
        stdin.write_all(&(body.len() as u32).to_be_bytes())?;
        stdin.write_all(&body)?;
        stdin.flush()?;
        let stdout = self.0.stdout.as_mut().unwrap();
        let mut size = [0; 4];
        stdout
            .read_exact(&mut size)
            .context("服务已退出，请检查是否重复启动或安装包未完整解压。")?;
        let n = u32::from_be_bytes(size) as usize;
        ensure!((1..=1024 * 1024).contains(&n), "服务响应异常");
        let mut buf = Zeroizing::new(vec![0; n]);
        stdout.read_exact(&mut buf)?;
        let mut msg: Value = serde_json::from_slice(&buf)?;
        ensure!(
            msg.get("error").is_none(),
            "操作失败，请检查中继状态或手机配对数量。"
        );
        Ok(msg["data"].take())
    }
    fn status(&mut self) -> Result<Status> {
        let state = self.rpc(json!({"command":"status"}))?;
        let devices = self.rpc(json!({"command":"devices"}))?;
        Ok(Status {
            state: state["relay"]["state"]
                .as_str()
                .unwrap_or("unavailable")
                .into(),
            active: state["activeWork"].as_u64().unwrap_or(0),
            devices: devices.as_array().context("无法读取设备")?.len(),
        })
    }
}

pub fn run(bin: PathBuf, dir: PathBuf, commands: Receiver<Action>, events: SyncSender<Event>) {
    let mut service: Option<Service> = None;
    let mut previous = Status::default();
    loop {
        let op = match commands.recv_timeout(Duration::from_secs(2)) {
            Ok(a) => Some(a),
            Err(RecvTimeoutError::Disconnected) => break,
            Err(RecvTimeoutError::Timeout) => None,
        };
        let changed = op.is_some();
        let result = (|| -> Result<Status> {
            match op {
                Some(Action::Start {
                    invite,
                    key,
                    remember,
                }) => {
                    ensure!(service.is_none(), "请先停止服务");
                    service = Some(Service::start(&bin, &dir, invite, key, remember)?)
                }
                Some(Action::Stop) => {
                    service.take();
                }
                Some(Action::Pair(manage)) => {
                    let svc = service.as_mut().context("请先启动服务")?;
                    let code =
                        svc.rpc(json!({"command":"pair","relay":true,"manageBots":manage}))?;
                    let Value::String(code) = code else {
                        bail!("未收到配对码")
                    };
                    let _ = events.send(Event::Code(Secret::new(code), SystemTime::now()));
                }
                None => {}
            }
            match service.as_mut() {
                Some(s) => s.status(),
                None => Ok(Status::default()),
            }
        })();
        match result {
            Ok(state) if changed || state != previous => {
                previous = state.clone();
                if events.send(Event::Status(state)).is_err() {
                    break;
                }
            }
            Err(e) => {
                if service
                    .as_mut()
                    .is_some_and(|s| !matches!(s.0.try_wait(), Ok(None)))
                {
                    service.take();
                    previous = Status::default();
                }
                if events.send(Event::Status(previous.clone())).is_err()
                    || events.send(Event::Error(e.to_string())).is_err()
                {
                    break;
                }
            }
            _ => {}
        }
    }
}
