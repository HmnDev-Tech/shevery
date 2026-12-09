pub const USER_SYSTEM: u32 = 0;

pub fn parse_pm_path(output: &str) -> Option<String> {
    output
        .lines()
        .filter_map(|line| line.trim().strip_prefix("package:"))
        .map(str::trim)
        .find(|path| !path.is_empty())
        .map(str::to_string)
}

pub fn parse_user_ids(output: &str) -> Vec<u32> {
    output
        .lines()
        .filter_map(|line| {
            let rest = &line[line.find("UserInfo{")? + "UserInfo{".len()..];
            rest.split(':').next()?.trim().parse::<u32>().ok()
        })
        .collect()
}

const FLAG_FULL: u32 = 0x400;

pub fn parse_system_user_full(output: &str) -> Option<bool> {
    output.lines().find_map(|line| {
        let rest = &line[line.find("UserInfo{")? + "UserInfo{".len()..];
        let info = &rest[..rest.find('}')?];
        if info.split(':').next()?.trim().parse::<u32>().ok()? != USER_SYSTEM {
            return None;
        }
        let flags = u32::from_str_radix(info.rsplit(':').next()?.trim(), 16).ok()?;
        Some(flags & FLAG_FULL != 0)
    })
}

pub fn parse_current_user(output: &str) -> Option<u32> {
    output
        .lines()
        .find_map(|line| line.trim().parse::<u32>().ok())
}

pub fn candidate_users(known: &[u32], current: Option<u32>) -> Vec<u32> {
    let mut rest: Vec<u32> = known.to_vec();
    rest.sort_unstable();

    let mut ordered = Vec::with_capacity(rest.len() + 2);
    ordered.push(USER_SYSTEM);
    ordered.extend(current);
    ordered.extend(rest);

    let mut seen = Vec::with_capacity(ordered.len());
    ordered.retain(|id| {
        if seen.contains(id) {
            false
        } else {
            seen.push(*id);
            true
        }
    });
    ordered
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ManagerApk {
    pub path: String,
    pub user_id: Option<u32>,
}

pub fn resolve_manager_apk<F>(package: &str, run: F) -> Option<ManagerApk>
where
    F: Fn(&[&str]) -> Option<String>,
{
    if let Some(path) = run(&["pm", "path", package])
        .as_deref()
        .and_then(parse_pm_path)
    {
        return Some(ManagerApk {
            path,
            user_id: None,
        });
    }

    let users = run(&["pm", "list", "users"]).unwrap_or_default();
    // A full user 0 means a standard device, where only user 0 hosts the manager.
    if parse_system_user_full(&users) == Some(true) {
        return None;
    }
    let known = parse_user_ids(&users);
    let current = run(&["am", "get-current-user"]).and_then(|out| parse_current_user(&out));

    candidate_users(&known, current)
        .into_iter()
        .find_map(|user_id| {
            let user = user_id.to_string();
            run(&["pm", "path", "--user", &user, package])
                .as_deref()
                .and_then(parse_pm_path)
                .map(|path| ManagerApk {
                    path,
                    user_id: Some(user_id),
                })
        })
}

pub fn run_command(argv: &[&str]) -> Option<String> {
    let (program, args) = argv.split_first()?;
    let output = std::process::Command::new(program)
        .args(args)
        .output()
        .ok()?;
    String::from_utf8(output.stdout).ok()
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::cell::RefCell;

    const PKG: &str = "com.hamondev.shevery";
    const APK: &str = "/data/app/~~abc==/com.hamondev.shevery-xyz==/base.apk";

    const PM_LIST_USERS_HSUM: &str =
        "Users:\n\tUserInfo{0:System User:811}\n\tUserInfo{10:Owner:c13} running\n\tUserInfo{11:Work profile:1030} running\n";
    const PM_LIST_USERS_SINGLE: &str = "Users:\n\tUserInfo{0:Owner:c13} running\n";
    const PM_LIST_USERS_WORK_PROFILE: &str =
        "Users:\n\tUserInfo{0:Owner:c13} running\n\tUserInfo{10:Work profile:1030} running\n";

    fn fake_device<'a>(
        users: &'a str,
        current: &'a str,
        installed_for: &'a [u32],
        log: &'a RefCell<Vec<String>>,
    ) -> impl Fn(&[&str]) -> Option<String> + 'a {
        move |argv: &[&str]| {
            log.borrow_mut().push(argv.join(" "));
            match argv {
                ["pm", "path", pkg] if *pkg == PKG => {
                    // `pm path` without `--user` queries user 0.
                    Some(if installed_for.contains(&0) {
                        format!("package:{APK}\n")
                    } else {
                        String::new()
                    })
                }
                ["pm", "path", "--user", user, pkg] if *pkg == PKG => {
                    let user: u32 = user.parse().ok()?;
                    Some(if installed_for.contains(&user) {
                        format!("package:{APK}\n")
                    } else {
                        String::new()
                    })
                }
                ["pm", "list", "users"] => Some(users.to_string()),
                ["am", "get-current-user"] => Some(current.to_string()),
                _ => None,
            }
        }
    }

    #[test]
    fn parse_pm_path_reads_first_package_line() {
        assert_eq!(
            parse_pm_path(&format!("package:{APK}\n")).as_deref(),
            Some(APK)
        );
        assert_eq!(
            parse_pm_path(&format!("  package: {APK}  \npackage:/other.apk\n")).as_deref(),
            Some(APK)
        );
        assert_eq!(parse_pm_path(""), None);
        assert_eq!(parse_pm_path("package:\n"), None);
    }

    #[test]
    fn parse_user_ids_handles_single_user_and_hsum_lists() {
        assert_eq!(parse_user_ids(PM_LIST_USERS_SINGLE), vec![0]);
        assert_eq!(parse_user_ids(PM_LIST_USERS_HSUM), vec![0, 10, 11]);
        assert!(parse_user_ids("Error: no users").is_empty());
    }

    #[test]
    fn parse_system_user_full_reads_user_zero_flags() {
        assert_eq!(parse_system_user_full(PM_LIST_USERS_SINGLE), Some(true));
        assert_eq!(parse_system_user_full(PM_LIST_USERS_HSUM), Some(false));
        assert_eq!(parse_system_user_full("Users:\n\tUserInfo{10:Owner:c13}\n"), None);
        assert_eq!(parse_system_user_full("Error: no users"), None);
    }

    #[test]
    fn parse_current_user_reads_decimal_id() {
        assert_eq!(parse_current_user("10\n"), Some(10));
        assert_eq!(parse_current_user("0"), Some(0));
        assert_eq!(parse_current_user("Error"), None);
    }

    #[test]
    fn candidate_users_prefers_system_then_foreground_user() {
        assert_eq!(candidate_users(&[0], Some(0)), vec![0]);
        assert_eq!(candidate_users(&[11, 0, 10], Some(10)), vec![0, 10, 11]);
        assert_eq!(candidate_users(&[0, 10, 12], Some(12)), vec![0, 12, 10]);
        // Discovery failed entirely: still probe user 0.
        assert_eq!(candidate_users(&[], None), vec![0]);
    }

    #[test]
    fn standard_device_resolves_with_plain_pm_path_only() {
        let log = RefCell::new(Vec::new());
        let run = fake_device(PM_LIST_USERS_SINGLE, "0", &[0], &log);
        let apk = resolve_manager_apk(PKG, run).unwrap();
        assert_eq!(
            apk,
            ManagerApk {
                path: APK.to_string(),
                user_id: None
            }
        );
        assert_eq!(*log.borrow(), vec![format!("pm path {PKG}")]);
    }

    #[test]
    fn hsum_device_resolves_manager_installed_for_user_10() {
        let log = RefCell::new(Vec::new());
        let run = fake_device(PM_LIST_USERS_HSUM, "10", &[10], &log);
        let apk = resolve_manager_apk(PKG, run).unwrap();
        assert_eq!(
            apk,
            ManagerApk {
                path: APK.to_string(),
                user_id: Some(10)
            }
        );
        assert!(log.borrow().contains(&format!("pm path --user 10 {PKG}")));
        assert!(!log.borrow().contains(&format!("pm path --user 11 {PKG}")));
    }

    #[test]
    fn hsum_device_without_current_user_still_scans_all_users() {
        let log = RefCell::new(Vec::new());
        let run = fake_device(PM_LIST_USERS_HSUM, "", &[11], &log);
        let apk = resolve_manager_apk(PKG, run).unwrap();
        assert_eq!(apk.user_id, Some(11));
    }

    #[test]
    fn missing_manager_returns_none() {
        let log = RefCell::new(Vec::new());
        let run = fake_device(PM_LIST_USERS_HSUM, "10", &[], &log);
        assert_eq!(resolve_manager_apk(PKG, run), None);
    }

    #[test]
    fn standard_device_never_uses_a_profile_copy() {
        let log = RefCell::new(Vec::new());
        let run = fake_device(PM_LIST_USERS_WORK_PROFILE, "0", &[10], &log);
        assert_eq!(resolve_manager_apk(PKG, run), None);
        assert!(!log.borrow().contains(&format!("pm path --user 10 {PKG}")));
    }

    #[test]
    fn unreadable_user_flags_still_scan_users() {
        let log = RefCell::new(Vec::new());
        let run = fake_device("Users:\n\tUserInfo{0}\n\tUserInfo{10}\n", "10", &[10], &log);
        assert_eq!(resolve_manager_apk(PKG, run).unwrap().user_id, Some(10));
    }
}
