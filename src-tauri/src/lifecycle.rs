//! 进程生命周期：脱离启动者进程树 + 异常终止检测。
//!
//! 背景：曾多次出现「进程无任何日志直接消失」。排查发现应用由 IDE/自动化工具
//! 启动时会成为其子进程（甚至位于「关闭即结束」的 Job Object 中），工具退出时
//! 整棵进程树被强制终止——不会触发 panic hook、RunEvent::Exit，也没有 WER 记录。

use std::path::{Path, PathBuf};
use std::sync::OnceLock;

const DETACHED_ENV: &str = "POMOTROID_DETACHED";
const MARKER_FILE: &str = "running.marker";

static MARKER_PATH: OnceLock<PathBuf> = OnceLock::new();

/// 启动环境诊断信息，在日志初始化后输出。
#[derive(Debug, Clone, Default)]
pub struct LaunchInfo {
    pub parent: Option<(u32, String)>,
    pub kill_on_close_job: bool,
    pub relaunched: bool,
}

/// Windows 发布版：若进程由非 Explorer 启动或位于「关闭即结束」的 Job 中，
/// 以脱离 Job 的方式重新启动自身并立即退出当前进程，
/// 让 Pomotroid 不随启动它的工具（终端、IDE、自动化代理等）一起被结束。
pub fn detach_from_launcher() {
    #[cfg(all(windows, not(debug_assertions)))]
    {
        if std::env::var_os(DETACHED_ENV).is_some() {
            return;
        }
        let info = launch_info();
        let parent_is_shell = info
            .parent
            .as_ref()
            .is_some_and(|(_, name)| name.eq_ignore_ascii_case("explorer.exe"));
        if parent_is_shell && !info.kill_on_close_job {
            return;
        }
        if relaunch_detached().is_ok() {
            std::process::exit(0);
        }
    }
}

#[cfg(all(windows, not(debug_assertions)))]
fn relaunch_detached() -> std::io::Result<()> {
    use std::os::windows::process::CommandExt;
    use std::process::{Command, Stdio};

    const CREATE_BREAKAWAY_FROM_JOB: u32 = 0x0100_0000;
    const CREATE_NEW_PROCESS_GROUP: u32 = 0x0000_0200;

    let exe = std::env::current_exe()?;
    let args: Vec<_> = std::env::args_os().skip(1).collect();
    let spawn = |flags: u32| {
        Command::new(&exe)
            .args(&args)
            .env(DETACHED_ENV, "1")
            .stdin(Stdio::null())
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .creation_flags(flags)
            .spawn()
    };
    if spawn(CREATE_BREAKAWAY_FROM_JOB | CREATE_NEW_PROCESS_GROUP).is_ok() {
        return Ok(());
    }
    // Job 禁止 breakaway：子进程仍会随 Job 一起被杀，交给桌面 Explorer 代为启动。
    if in_kill_on_close_job() {
        return relaunch_via_shell(&exe, &args);
    }
    spawn(CREATE_NEW_PROCESS_GROUP).map(|_| ())
}

/// 通过已运行的桌面 Explorer 启动自身：新进程是 Explorer 的子进程，不在当前 Job 中。
/// 时间戳文件防止「新进程仍在 Job 中」时无限循环重启。
#[cfg(all(windows, not(debug_assertions)))]
fn relaunch_via_shell(exe: &Path, args: &[std::ffi::OsString]) -> std::io::Result<()> {
    use std::io::{Error, ErrorKind};

    let unsupported = |msg: &str| Err(Error::new(ErrorKind::Unsupported, msg.to_string()));
    if !args.is_empty() {
        return unsupported("explorer handoff cannot forward arguments");
    }
    if !shell_running() {
        return unsupported("desktop explorer is not running");
    }
    let stamp = std::env::temp_dir().join("pomotroid-detach.stamp");
    let recent = std::fs::metadata(&stamp)
        .and_then(|m| m.modified())
        .ok()
        .and_then(|t| t.elapsed().ok())
        .is_some_and(|age| age < std::time::Duration::from_secs(30));
    if recent {
        return unsupported("explorer handoff attempted recently");
    }
    std::fs::write(&stamp, std::process::id().to_string())?;

    let windir = std::env::var_os("SystemRoot").unwrap_or_else(|| "C:\\Windows".into());
    let mut helper = std::process::Command::new(Path::new(&windir).join("explorer.exe"))
        .arg(exe)
        .spawn()?;
    // 等待中转的 explorer.exe 把启动请求交给桌面 Explorer 后再退出。
    for _ in 0..100 {
        if helper.try_wait()?.is_some() {
            break;
        }
        std::thread::sleep(std::time::Duration::from_millis(100));
    }
    Ok(())
}

#[cfg(all(windows, not(debug_assertions)))]
fn shell_running() -> bool {
    process_snapshot()
        .iter()
        .any(|(_, _, name)| name.eq_ignore_ascii_case("explorer.exe"))
}

pub fn launch_info() -> LaunchInfo {
    LaunchInfo {
        parent: parent_process(),
        kill_on_close_job: in_kill_on_close_job(),
        relaunched: std::env::var_os(DETACHED_ENV).is_some(),
    }
}

#[cfg(windows)]
fn in_kill_on_close_job() -> bool {
    use windows_sys::Win32::System::JobObjects::{
        JobObjectExtendedLimitInformation, QueryInformationJobObject,
        JOBOBJECT_EXTENDED_LIMIT_INFORMATION, JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE,
    };
    // SAFETY: 传入空 Job 句柄表示查询当前进程所在的 Job；缓冲区大小与结构体一致。
    unsafe {
        let mut info: JOBOBJECT_EXTENDED_LIMIT_INFORMATION = std::mem::zeroed();
        let ok = QueryInformationJobObject(
            std::ptr::null_mut(),
            JobObjectExtendedLimitInformation,
            (&mut info as *mut JOBOBJECT_EXTENDED_LIMIT_INFORMATION).cast(),
            std::mem::size_of::<JOBOBJECT_EXTENDED_LIMIT_INFORMATION>() as u32,
            std::ptr::null_mut(),
        );
        ok != 0 && info.BasicLimitInformation.LimitFlags & JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE != 0
    }
}

#[cfg(not(windows))]
fn in_kill_on_close_job() -> bool {
    false
}

#[cfg(windows)]
fn process_snapshot() -> Vec<(u32, u32, String)> {
    use windows_sys::Win32::Foundation::{CloseHandle, INVALID_HANDLE_VALUE};
    use windows_sys::Win32::System::Diagnostics::ToolHelp::{
        CreateToolhelp32Snapshot, Process32FirstW, Process32NextW, PROCESSENTRY32W,
        TH32CS_SNAPPROCESS,
    };

    let mut entries = Vec::new();
    // SAFETY: 标准 Toolhelp 快照遍历，句柄在函数结束前关闭。
    unsafe {
        let snap = CreateToolhelp32Snapshot(TH32CS_SNAPPROCESS, 0);
        if snap == INVALID_HANDLE_VALUE {
            return entries;
        }
        let mut entry: PROCESSENTRY32W = std::mem::zeroed();
        entry.dwSize = std::mem::size_of::<PROCESSENTRY32W>() as u32;
        let mut ok = Process32FirstW(snap, &mut entry);
        while ok != 0 {
            let len = entry.szExeFile.iter().position(|&c| c == 0).unwrap_or(entry.szExeFile.len());
            entries.push((
                entry.th32ProcessID,
                entry.th32ParentProcessID,
                String::from_utf16_lossy(&entry.szExeFile[..len]),
            ));
            ok = Process32NextW(snap, &mut entry);
        }
        CloseHandle(snap);
    }
    entries
}

#[cfg(windows)]
fn parent_process() -> Option<(u32, String)> {
    let me = std::process::id();
    let entries = process_snapshot();
    let parent_pid = entries.iter().find(|(pid, _, _)| *pid == me)?.1;
    let name = entries
        .iter()
        .find(|(pid, _, _)| *pid == parent_pid)
        .map(|(_, _, name)| name.clone())
        .unwrap_or_else(|| "<exited>".into());
    Some((parent_pid, name))
}

#[cfg(not(windows))]
fn parent_process() -> Option<(u32, String)> {
    None
}

/// 检查上次运行是否未正常退出，并为本次运行写入标记。
/// 返回上次遗留标记的内容（存在即说明上次被外部终止、崩溃或系统关机）。
pub fn begin_run(data_dir: &Path) -> Option<String> {
    let path = data_dir.join(MARKER_FILE);
    let previous = std::fs::read_to_string(&path).ok();
    let started = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or_default();
    let content = format!(
        "pid={} started_unix={} version={}",
        std::process::id(),
        started,
        env!("CARGO_PKG_VERSION")
    );
    if let Err(e) = std::fs::write(&path, content) {
        log::warn!("[app] failed to write run marker: {e}");
    }
    let _ = MARKER_PATH.set(path);
    previous
}

/// 正常退出时删除运行标记。
pub fn end_run() {
    if let Some(path) = MARKER_PATH.get() {
        let _ = std::fs::remove_file(path);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn begin_run_reports_marker_left_by_previous_run() {
        let dir = std::env::temp_dir().join(format!("pomotroid-lifecycle-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let _ = std::fs::remove_file(dir.join(MARKER_FILE));

        assert!(begin_run(&dir).is_none(), "clean first start");
        let previous = begin_run(&dir).expect("marker from un-ended run");
        assert!(previous.contains(&format!("pid={}", std::process::id())));

        std::fs::remove_dir_all(&dir).unwrap();
    }
}
