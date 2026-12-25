//! Native, DPI-aware Win32 controls. Window handles and painting stay on the UI
//! thread. IPC and enrollment run on a separate controller thread.
use super::controller::{self, Action, Endpoint, Event, Secret, Status};
use anyhow::{Context, Result, ensure};
use qrcode::{Color, QrCode};
use std::{
    cell::{Cell, RefCell},
    path::PathBuf,
    ptr::{null, null_mut},
    sync::mpsc::{Receiver, SyncSender, sync_channel},
    time::{Duration, SystemTime},
};
use windows_sys::Win32::{
    Foundation::*,
    Graphics::Gdi::*,
    System::LibraryLoader::GetModuleHandleW,
    UI::{
        Controls::{DRAWITEMSTRUCT, EM_SETLIMITTEXT, ODS_DISABLED, ODS_FOCUS, ODS_SELECTED},
        HiDpi::*,
        Input::KeyboardAndMouse::{EnableWindow, SetFocus},
        WindowsAndMessaging::*,
    },
};
use wtbot_runtime::{
    relay::Invitation,
    windows::{data_dir, exclusive, private_dir},
};
use zeroize::Zeroizing;

const INVITE: i32 = 101;
const KEY: i32 = 102;
const REMEMBER: i32 = 103;
const START: i32 = 104;
const MANAGE: i32 = 105;
const PAIR: i32 = 106;
const SETTINGS: i32 = 110;
const CUSTOM: i32 = 107;
const URL: i32 = 108;
const MODEL: i32 = 109;
const INK: u32 = 0x342519;
const SUB: u32 = 0x746552;
const TEAL: u32 = 0x655700;
const PALE: u32 = 0xf7f6f3;
const WHITE: u32 = 0xffffff;

fn wide(s: &str) -> Vec<u16> {
    s.encode_utf16().chain([0]).collect()
}

pub fn error(text: &str) {
    // SAFETY: pointers are nul-terminated UTF-16 for the duration of MessageBoxW.
    unsafe {
        MessageBoxW(
            null_mut(),
            wide(text).as_ptr(),
            wide("WT-Bot").as_ptr(),
            MB_OK | MB_ICONWARNING,
        );
    }
}

struct Window {
    hwnd: HWND,
    bin: PathBuf,
    dpi: i32,
    dir: PathBuf,
    fonts: [HFONT; 4],
    tx: SyncSender<Action>,
    rx: Receiver<Event>,
    status: RefCell<Status>,
    busy: Cell<bool>,
    qr: RefCell<Option<(QrCode, SystemTime)>>,
}

impl Window {
    fn px(&self, n: i32) -> i32 {
        (n * self.dpi + 48) / 96
    }
    fn rect(&self, x: i32, y: i32, w: i32, h: i32) -> RECT {
        RECT {
            left: self.px(x),
            top: self.px(y),
            right: self.px(x + w),
            bottom: self.px(y + h),
        }
    }
    fn item(&self, id: i32) -> HWND {
        // SAFETY: hwnd is owned by this message loop.
        unsafe { GetDlgItem(self.hwnd, id) }
    }
    fn checked(&self, id: i32) -> bool {
        unsafe { SendMessageW(self.item(id), BM_GETCHECK, 0, 0) == 1 }
    }
    fn secret(&self, id: i32) -> Secret {
        let mut buf = Zeroizing::new(vec![0u16; 8194]);
        let n = unsafe { GetWindowTextW(self.item(id), buf.as_mut_ptr(), buf.len() as i32) };
        let raw = Secret::new(String::from_utf16_lossy(&buf[..n as usize]));
        Secret::new(raw.trim().to_string())
    }
    fn create(&self) -> Result<()> {
        // SAFETY: all controls are child windows. The parent owns them until WM_DESTROY.
        unsafe {
            let edit = ES_AUTOHSCROLL | ES_PASSWORD;
            for (id, kind, label, style, x, y, w, h) in [
                (
                    SETTINGS,
                    "BUTTON",
                    "模型设置",
                    BS_OWNERDRAW,
                    254,
                    23,
                    118,
                    37,
                ),
                (INVITE, "EDIT", "", edit, 36, 111, 336, 30),
                (
                    CUSTOM,
                    "BUTTON",
                    "快速连接单个 OpenAI 兼容接口",
                    BS_AUTOCHECKBOX,
                    36,
                    149,
                    336,
                    26,
                ),
                (URL, "EDIT", "", ES_AUTOHSCROLL, 36, 204, 336, 30),
                (MODEL, "EDIT", "", ES_AUTOHSCROLL, 36, 263, 336, 30),
                (KEY, "EDIT", "", edit, 36, 324, 336, 30),
                (
                    REMEMBER,
                    "BUTTON",
                    "在此 Windows 账户保存密钥",
                    BS_AUTOCHECKBOX,
                    36,
                    361,
                    333,
                    28,
                ),
                (
                    START,
                    "BUTTON",
                    "连接并启动",
                    BS_OWNERDRAW,
                    36,
                    401,
                    336,
                    46,
                ),
                (
                    MANAGE,
                    "BUTTON",
                    "允许这台手机管理 Bot",
                    BS_AUTOCHECKBOX,
                    459,
                    378,
                    278,
                    27,
                ),
                (
                    PAIR,
                    "BUTTON",
                    "生成配对二维码",
                    BS_OWNERDRAW,
                    455,
                    424,
                    300,
                    44,
                ),
            ] {
                let ctl = CreateWindowExW(
                    if kind == "EDIT" { WS_EX_CLIENTEDGE } else { 0 },
                    wide(kind).as_ptr(),
                    wide(label).as_ptr(),
                    WS_CHILD | WS_VISIBLE | WS_TABSTOP | style as u32,
                    self.px(x),
                    self.px(y),
                    self.px(w),
                    self.px(h),
                    self.hwnd,
                    id as HMENU,
                    GetModuleHandleW(null()),
                    null(),
                );
                ensure!(!ctl.is_null(), "无法创建窗口控件");
                SendMessageW(ctl, WM_SETFONT, self.fonts[0] as usize, 1);
                if kind == "EDIT" {
                    SendMessageW(ctl, EM_SETLIMITTEXT, 8192, 0);
                }
            }
            if let Ok((saved, _)) = controller::saved_model(&self.dir) {
                if !saved.url.is_empty() {
                    SendMessageW(self.item(CUSTOM), BM_SETCHECK, 1, 0);
                    SetWindowTextW(self.item(URL), wide(&saved.url).as_ptr());
                    SetWindowTextW(self.item(MODEL), wide(&saved.model).as_ptr());
                }
                SendMessageW(self.item(REMEMBER), BM_SETCHECK, 1, 0);
            }
            ensure!(SetTimer(self.hwnd, 1, 200, None) != 0, "无法创建状态计时器");
        }
        self.refresh();
        Ok(())
    }
    fn refresh(&self) {
        let s = self.status.borrow();
        let running = !s.state.is_empty();
        let idle = !self.busy.get();
        unsafe {
            for id in [URL, MODEL] {
                ShowWindow(
                    self.item(id),
                    if self.checked(CUSTOM) {
                        SW_SHOW
                    } else {
                        SW_HIDE
                    },
                );
            }
            for id in [INVITE, CUSTOM, URL, MODEL, KEY, REMEMBER] {
                EnableWindow(self.item(id), (idle && !running) as i32);
            }
            EnableWindow(self.item(START), idle as i32);
            for id in [PAIR, MANAGE] {
                EnableWindow(self.item(id), (idle && s.state == "online") as i32);
            }
            let text = if !idle {
                "处理中…"
            } else if running {
                "停止服务"
            } else {
                "连接并启动"
            };
            SetWindowTextW(self.item(START), wide(text).as_ptr());
            InvalidateRect(self.hwnd, null(), 0);
            for id in [START, PAIR, SETTINGS] {
                InvalidateRect(self.item(id), null(), 0);
            }
        }
    }
    fn send(&self, a: Action) {
        if self.tx.try_send(a).is_ok() {
            self.busy.set(true);
            self.qr.borrow_mut().take();
            self.refresh();
        } else {
            error("后台服务没有响应，请重新启动窗口。")
        }
    }
    fn confirm(&self, msg: &str) -> bool {
        unsafe {
            MessageBoxW(
                self.hwnd,
                wide(msg).as_ptr(),
                wide("WT-Bot").as_ptr(),
                MB_OKCANCEL | MB_ICONINFORMATION,
            ) == IDOK
        }
    }
    fn may_stop(&self) -> bool {
        let busy = self.status.borrow().active > 0;
        !busy || self.confirm("还有消息正在处理，确定停止桌面服务吗？")
    }
    fn click(&self, id: i32) {
        if self.busy.get() {
            return;
        }
        if id == SETTINGS {
            use std::os::windows::process::CommandExt;
            use std::process::{Command, Stdio};
            let child = Command::new(self.bin.join("node.exe"))
                .arg(self.bin.join("worker/dist/editor.js"))
                .arg(self.bin.join("wtbot-runtime.exe"))
                .current_dir(&self.bin)
                .stdin(Stdio::null())
                .stdout(Stdio::null())
                .stderr(Stdio::null())
                .creation_flags(windows_sys::Win32::System::Threading::CREATE_NO_WINDOW)
                .spawn();
            if child.is_err() {
                error("无法打开模型设置，请检查安装文件。");
            }
            return;
        }
        if id == CUSTOM {
            unsafe {
                SetWindowTextW(self.item(KEY), wide("").as_ptr());
            }
            self.refresh();
            return;
        }
        if id == PAIR {
            self.send(Action::Pair(self.checked(MANAGE)));
            return;
        }
        if id != START {
            return;
        }
        if !self.status.borrow().state.is_empty() {
            if self.may_stop() {
                self.send(Action::Stop);
            }
            return;
        }
        let invite = self.secret(INVITE);
        let endpoint = if self.checked(CUSTOM) {
            let url = self.secret(URL).to_string();
            let model = self.secret(MODEL).to_string();
            if let Err(e) = wtbot_runtime::desktop_model::selector(&url, &model) {
                error(&e.to_string());
                return;
            }
            Endpoint { url, model }
        } else {
            Endpoint::default()
        };
        let key = self.secret(KEY);
        if key.is_empty()
            && !self.dir.join("model.dpapi").is_file()
            && (self.checked(CUSTOM) || !wtbot_runtime::library::configured(&self.dir))
        {
            error("请点「模型设置」添加并启用模型，或在主窗口填写 API Key。");
            return;
        }
        if !invite.is_empty() {
            let Ok(code) = Invitation::decode(&invite) else {
                error("请粘贴完整的 wtrelay1. 中继邀请码。");
                return;
            };
            if !self.confirm(&format!(
                "请核对中继地址\n\n{}\n\n继续将使用此邀请登记这台电脑。",
                code.url
            )) {
                return;
            }
        } else if !self.dir.join("relay.json").is_file() {
            error("请先粘贴管理员发给你的中继邀请码。");
            return;
        }
        self.send(Action::Start {
            invite,
            endpoint,
            key,
            remember: self.checked(REMEMBER),
        });
    }
    fn tick(&self) {
        while let Ok(event) = self.rx.try_recv() {
            match event {
                Event::Status(s) => {
                    if s.devices != self.status.borrow().devices || s.state != "online" {
                        self.qr.borrow_mut().take();
                    }
                    if !s.state.is_empty() {
                        unsafe {
                            for id in [KEY, INVITE] {
                                SetWindowTextW(self.item(id), wide("").as_ptr());
                            }
                        }
                    }
                    self.status.replace(s);
                    self.busy.set(false);
                    self.refresh();
                }
                Event::Code(code, at) => {
                    if let Ok(q) = QrCode::new(code.as_bytes()) {
                        self.qr.replace(Some((q, at)));
                    } else {
                        error("二维码过大，请联系中继管理员。")
                    }
                }
                Event::Error(e) => error(&e),
            }
        }
        if self
            .qr
            .borrow()
            .as_ref()
            .is_some_and(|(_, at)| at.elapsed().map_or(true, |t| t >= Duration::from_secs(300)))
        {
            self.qr.borrow_mut().take();
            self.refresh();
        }
    }
    fn label(&self, dc: HDC, area: RECT, text: &str, font: usize, color: u32, center: bool) {
        let mut rect = area;
        let flags = DT_SINGLELINE
            | DT_VCENTER
            | DT_NOPREFIX
            | DT_END_ELLIPSIS
            | if center { DT_CENTER } else { DT_LEFT };
        // SAFETY: dc is valid for the paint call. Restore the previous font before returning.
        unsafe {
            let prev = SelectObject(dc, self.fonts[font]);
            SetBkMode(dc, TRANSPARENT as i32);
            SetTextColor(dc, color);
            DrawTextW(dc, wide(text).as_ptr(), -1, &mut rect, flags);
            SelectObject(dc, prev);
        }
    }
    fn button(&self, b: &DRAWITEMSTRUCT) {
        let down = b.itemState & ODS_SELECTED != 0;
        let disabled = b.itemState & ODS_DISABLED != 0;
        let mut text = [0u16; 64];
        let n = unsafe { GetWindowTextW(b.hwndItem, text.as_mut_ptr(), 64) };
        let color = if disabled {
            0xece7e1
        } else if down {
            INK
        } else {
            TEAL
        };
        fill(b.hDC, b.rcItem, color);
        self.label(
            b.hDC,
            b.rcItem,
            &String::from_utf16_lossy(&text[..n as usize]),
            1,
            if disabled { SUB } else { WHITE },
            true,
        );
        if b.itemState & ODS_FOCUS != 0 {
            unsafe {
                DrawFocusRect(b.hDC, &b.rcItem);
            }
        }
    }
    fn paint(&self, dc: HDC) {
        fill(dc, self.rect(0, 0, 800, 510), WHITE);
        fill(dc, self.rect(408, 0, 392, 510), PALE);
        let s = self.status.borrow();
        let state = match s.state.as_str() {
            "online" => "中继已连接",
            "connecting" => "连接中…",
            "denied" => "授权失效",
            "unavailable" => "中继重连中",
            _ => "服务已停止",
        };
        let txt = |x, y, w, h, t: &str, f, c| self.label(dc, self.rect(x, y, w, h), t, f, c, false);
        txt(36, 17, 140, 44, "WT-Bot", 3, INK);
        txt(
            154,
            30,
            98,
            25,
            state,
            0,
            if s.state == "online" { TEAL } else { SUB },
        );
        txt(
            36,
            80,
            340,
            26,
            if self.dir.join("relay.json").is_file() {
                "中继邀请码    留空沿用当前登记"
            } else {
                "中继邀请码"
            },
            1,
            INK,
        );
        if self.checked(CUSTOM) {
            txt(
                36,
                178,
                340,
                24,
                "Base URL   如 https://api.example.org/v1",
                0,
                INK,
            );
            txt(36, 237, 340, 24, "模型 ID", 0, INK);
        } else {
            txt(36, 196, 340, 30, "快速连接 · DeepSeek 官方接口", 1, INK);
            txt(
                36,
                231,
                340,
                24,
                "启动后，在手机上为 Bot 选择模型。",
                0,
                SUB,
            );
            txt(
                36,
                258,
                340,
                24,
                "已在「模型设置」启用模型时，密钥可留空。",
                0,
                SUB,
            );
        }
        txt(
            36,
            297,
            340,
            24,
            if self.dir.join("model.dpapi").is_file() {
                "API Key    设置未变时可留空"
            } else {
                "API Key"
            },
            1,
            INK,
        );
        txt(
            36,
            462,
            344,
            24,
            "可最小化运行。关闭窗口会停止服务。",
            0,
            SUB,
        );
        txt(455, 24, 176, 36, "手机配对", 2, INK);
        self.label(
            dc,
            self.rect(626, 25, 130, 36),
            &format!("已配对 {} 台", s.devices),
            0,
            SUB,
            true,
        );
        let r = self.rect(455, 68, 300, 300);
        fill(dc, r, WHITE);
        if let Some((qr, _)) = &*self.qr.borrow() {
            let n = qr.width() as i32;
            let step = (r.right - r.left) / (n + 8);
            let x = r.left + (r.right - r.left - step * n) / 2;
            let y = r.top + (r.bottom - r.top - step * n) / 2;
            for i in 0..n {
                for j in 0..n {
                    if qr[(i as usize, j as usize)] == Color::Dark {
                        let left = x + i * step;
                        let top = y + j * step;
                        let cell = RECT {
                            left,
                            top,
                            right: left + step,
                            bottom: top + step,
                        };
                        unsafe {
                            FillRect(dc, &cell, GetStockObject(BLACK_BRUSH) as HBRUSH);
                        }
                    }
                }
            }
        } else {
            for (y, t, f, c) in [
                (142, "在安卓手机上打开 WT-Bot", 1, INK),
                (180, "设置 → 桌面 Runtime → 扫描二维码", 0, SUB),
                (229, "首次创建 Bot 时", 0, SUB),
                (255, "请勾选下方的管理权限", 0, SUB),
            ] {
                self.label(dc, self.rect(456, y, 298, 27), t, f, c, true);
            }
        }
        self.label(
            dc,
            self.rect(440, 475, 330, 22),
            "配对码 5 分钟内有效，仅供自己的手机扫描",
            0,
            SUB,
            true,
        );
    }
}

fn fill(dc: HDC, rect: RECT, color: u32) {
    unsafe {
        let brush = CreateSolidBrush(color);
        FillRect(dc, &rect, brush);
        DeleteObject(brush);
    }
}

// SAFETY: WM_NCCREATE can arrive before initialization. GWLP_USERDATA is
// installed only while the boxed Window is alive, on this UI thread.
unsafe extern "system" fn procedure(hwnd: HWND, msg: u32, w: WPARAM, l: LPARAM) -> LRESULT {
    unsafe {
        let ptr = GetWindowLongPtrW(hwnd, GWLP_USERDATA) as *const Window;
        if let Some(ui) = ptr.as_ref() {
            match msg {
                WM_PAINT => {
                    let mut ps = PAINTSTRUCT::default();
                    let dc = BeginPaint(hwnd, &mut ps);
                    ui.paint(dc);
                    EndPaint(hwnd, &ps);
                    return 0;
                }
                WM_DRAWITEM if l != 0 => {
                    ui.button(&*(l as *const DRAWITEMSTRUCT));
                    return 1;
                }
                WM_COMMAND if (w >> 16) == 0 => {
                    ui.click((w & 65535) as i32);
                    return 0;
                }
                WM_TIMER => {
                    ui.tick();
                    return 0;
                }
                WM_CLOSE => {
                    if ui.may_stop() {
                        DestroyWindow(hwnd);
                    }
                    return 0;
                }
                WM_DESTROY => {
                    SetWindowLongPtrW(hwnd, GWLP_USERDATA, 0);
                    PostQuitMessage(0);
                    return 0;
                }
                WM_CTLCOLORSTATIC | WM_CTLCOLORBTN => {
                    let color = if l as HWND == ui.item(MANAGE) {
                        PALE
                    } else {
                        WHITE
                    };
                    let dc = w as HDC;
                    SetTextColor(dc, INK);
                    SetBkColor(dc, color);
                    SetDCBrushColor(dc, color);
                    return GetStockObject(DC_BRUSH) as isize;
                }
                _ => {}
            }
        }
        DefWindowProcW(hwnd, msg, w, l)
    }
}

pub fn run() -> Result<()> {
    let dir = data_dir()?;
    private_dir(&dir)?;
    let _lock =
        exclusive(&dir.join("desktop.lock")).context("WT-Bot 已打开，或数据目录不可写。")?;
    let bin = std::env::current_exe()?
        .parent()
        .context("无法定位程序目录")?
        .join("runtime");
    for f in [
        "wtbot-runtime.exe",
        "node.exe",
        "worker/dist/index.js",
        "worker/node_modules/@earendil-works/pi-durable/dist/index.js",
        "worker/node_modules/@earendil-works/pi-ai/dist/index.js",
    ] {
        ensure!(
            bin.join(f).is_file(),
            "缺少 {f}。请先完整解压 ZIP，再启动 WT-Bot.exe。"
        );
    }
    let (tx, commands) = sync_channel(2);
    let (events, rx) = sync_channel(8);
    let editor_bin = bin.clone();
    let data = dir.clone();
    let thread = std::thread::spawn(move || controller::run(bin, data, commands, events));
    // SAFETY: the class name and main window storage outlive dispatch. No GUI
    // handles cross threads and all selected GDI objects are released at exit.
    unsafe {
        SetProcessDpiAwarenessContext(DPI_AWARENESS_CONTEXT_SYSTEM_AWARE);
        let dpi = GetDpiForSystem() as i32;
        let name = wide("WTBotDesktop");
        let class = WNDCLASSW {
            lpfnWndProc: Some(procedure),
            hInstance: GetModuleHandleW(null()),
            hCursor: LoadCursorW(null_mut(), IDC_ARROW),
            hIcon: LoadIconW(null_mut(), IDI_APPLICATION),
            lpszClassName: name.as_ptr(),
            ..Default::default()
        };
        ensure!(RegisterClassW(&class) != 0, "窗口注册失败");
        let style = WS_CAPTION | WS_SYSMENU | WS_MINIMIZEBOX | WS_CLIPCHILDREN;
        let mut r = RECT {
            left: 0,
            top: 0,
            right: (800 * dpi + 48) / 96,
            bottom: (510 * dpi + 48) / 96,
        };
        AdjustWindowRect(&mut r, style, 0);
        let width = r.right - r.left;
        let height = r.bottom - r.top;
        let hwnd = CreateWindowExW(
            0,
            name.as_ptr(),
            wide("WT-Bot  ·  桌面服务").as_ptr(),
            style,
            ((GetSystemMetrics(SM_CXSCREEN) - width) / 2).max(0),
            ((GetSystemMetrics(SM_CYSCREEN) - height) / 2).max(0),
            width,
            height,
            null_mut(),
            null_mut(),
            class.hInstance,
            null(),
        );
        ensure!(!hwnd.is_null(), "窗口创建失败");
        let fonts = [(14, 400), (15, 600), (21, 600), (32, 700)].map(|(size, weight)| {
            CreateFontW(
                -(size * dpi + 48) / 96,
                0,
                0,
                0,
                weight,
                0,
                0,
                0,
                DEFAULT_CHARSET as u32,
                0,
                0,
                CLEARTYPE_QUALITY as u32,
                0,
                wide("Microsoft YaHei UI").as_ptr(),
            )
        });
        let ui = Box::new(Window {
            hwnd,
            bin: editor_bin,
            dpi,
            dir,
            fonts,
            tx,
            rx,
            status: RefCell::default(),
            busy: Cell::new(false),
            qr: RefCell::default(),
        });
        SetWindowLongPtrW(hwnd, GWLP_USERDATA, (&*ui as *const Window) as isize);
        ui.create()?;
        ShowWindow(hwnd, SW_SHOW);
        SetFocus(ui.item(if ui.dir.join("relay.json").is_file() {
            KEY
        } else {
            INVITE
        }));
        let mut message = MSG::default();
        while GetMessageW(&mut message, null_mut(), 0, 0) > 0 {
            if IsDialogMessageW(hwnd, &message) == 0 {
                TranslateMessage(&message);
                DispatchMessageW(&message);
            }
        }
        drop(ui);
        for font in fonts {
            DeleteObject(font);
        }
    }
    let _ = thread.join();
    Ok(())
}
