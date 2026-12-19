// The supervisor detaches stdout/stderr before monitoring the child. Use logd
// so unexpected child exits can still be correlated with the manager's Binder log.
#[cfg(target_os = "android")]
fn log(priority: libc::c_int, message: &str) {
    #[link(name = "log")]
    extern "C" {
        fn __android_log_write(
            priority: libc::c_int,
            tag: *const libc::c_char,
            text: *const libc::c_char,
        ) -> libc::c_int;
    }

    // Exit summaries contain only fixed text and process status values.
    if let Ok(message) = std::ffi::CString::new(message) {
        // Both C strings stay valid for the duration of this call.
        unsafe {
            __android_log_write(priority, c"ShizukuStarter".as_ptr(), message.as_ptr());
        }
    }
}

#[cfg(not(target_os = "android"))]
fn log(_priority: libc::c_int, message: &str) {
    eprintln!("{message}");
}

pub fn info(message: &str) {
    log(4, message); // ANDROID_LOG_INFO
}

pub fn error(message: &str) {
    log(6, message); // ANDROID_LOG_ERROR
}

pub fn child_exit_message(pid: libc::pid_t, status: libc::c_int, uptime_secs: u64) -> String {
    let outcome = if libc::WIFEXITED(status) {
        format!("exit_code={}", libc::WEXITSTATUS(status))
    } else if libc::WIFSIGNALED(status) {
        format!("signal={}", libc::WTERMSIG(status))
    } else {
        format!("unrecognized_wait_status={status}")
    };
    format!("shizuku_server pid={pid} ended: {outcome}, uptime_s={uptime_secs}")
}

#[cfg(test)]
mod tests {
    use super::child_exit_message;

    #[test]
    fn distinguishes_normal_exit_from_signal() {
        assert_eq!(
            child_exit_message(123, 51 << 8, 7),
            "shizuku_server pid=123 ended: exit_code=51, uptime_s=7",
        );
        assert_eq!(
            child_exit_message(123, libc::SIGKILL, 7),
            format!(
                "shizuku_server pid=123 ended: signal={}, uptime_s=7",
                libc::SIGKILL
            ),
        );
    }
}
