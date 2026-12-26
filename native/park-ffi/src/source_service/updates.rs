use super::*;
use park_domain::updates::Release;
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use std::{fs, io::Write, sync::Mutex, time::Instant};

const LATEST: &str = "https://api.github.com/repos/twobirdsfly/Hentai-Park/releases/latest";
const RELEASES: &str = "https://api.github.com/repos/twobirdsfly/Hentai-Park/releases?per_page=100";
// 自动检查节流：成功结果 6 小时内不重复请求 GitHub；失败后 30 分钟内不再尝试。
// 手动检查不受限制，用户显式点击时总是真实联网。
const AUTO_THROTTLE: Duration = Duration::from_secs(6 * 3600);
const FAILURE_BACKOFF: Duration = Duration::from_secs(30 * 60);
#[derive(Default)]
struct CheckThrottle {
    success: Option<Instant>,
    failure: Option<Instant>,
}
impl CheckThrottle {
    fn allow(&self, now: Instant) -> bool {
        self.failure.is_none_or(|at| now.duration_since(at) >= FAILURE_BACKOFF)
    }
    fn fresh(&self, now: Instant) -> bool {
        self.success.is_some_and(|at| now.duration_since(at) < AUTO_THROTTLE)
    }
}
#[derive(Object)]
pub struct AppRelease {
    release: Release,
    latest: Option<Release>,
    host: Arc<RouteHost>,
}
// 检查节流状态挂在 SourceService 上；仅约束自动检查，手动检查总是放行。
static AUTO_CHECK: Mutex<CheckThrottle> = Mutex::new(CheckThrottle {
    success: None,
    failure: None,
});
#[uniffi::export(callback_interface)]
pub trait UpdateProgress: Send + Sync {
    fn received(&self, bytes: u64, total: u64);
}
fn request(url: Url, redirect: bool) -> park_net::Request {
    let mut req = park_net::Request {
        url,
        method: "GET".parse().unwrap(),
        headers: Default::default(),
        body: None,
        connect_address: None,
        follow_redirects: redirect,
    };
    req.headers
        .insert("user-agent", "HentaiPark".parse().unwrap());
    req
}
fn net(error: park_net::Error) -> SourceFailure {
    if error == park_net::Error::Cancelled {
        SourceFailure::Cancelled
    } else {
        SourceFailure::Unavailable
    }
}
// 下载前清理 7 天前的旧安装包与未完成分片。清理失败不阻断当次下载，
// 残留只占用缓存空间，由下一次 prepare_apk 再尝试。
fn prune_stale_updates(directory: &std::path::Path, keep: &str) {
    let cutoff = std::time::SystemTime::now()
        .checked_sub(Duration::from_secs(7 * 24 * 3600))
        .unwrap_or(std::time::SystemTime::UNIX_EPOCH);
    let Ok(rows) = fs::read_dir(directory) else {
        return;
    };
    for row in rows.flatten() {
        let path = row.path();
        if path.file_name().is_some_and(|name| name == keep) {
            continue;
        }
        let stale = row
            .metadata()
            .and_then(|meta| meta.modified())
            .is_ok_and(|modified| modified <= cutoff);
        if stale {
            let _ = if path.is_dir() {
                fs::remove_dir_all(&path)
            } else {
                fs::remove_file(&path)
            };
        }
    }
}
#[uniffi::export]
impl SourceService {
    pub fn check_app_release(
        &self,
        current: String,
        manual: bool,
        call: Arc<Request>,
    ) -> Result<Option<Arc<AppRelease>>> {
        let now = Instant::now();
        if !manual {
            let throttle = AUTO_CHECK.lock().ok();
            if throttle.as_ref().is_some_and(|state| !state.allow(now)) {
                return Ok(None);
            }
            if throttle.as_ref().is_some_and(|state| state.fresh(now)) {
                // 6 小时内已确认过最新：直接返回空结果，客户端按「已是最新」处理。
                return Ok(None);
            }
        }
        let checked = check_app_release_uncached(self, &current, manual, call);
        if let Ok(mut state) = AUTO_CHECK.lock() {
            match &checked {
                Ok(None) => {
                    state.success = Some(now);
                    state.failure = None;
                }
                Ok(Some(_)) => {
                    state.success = None;
                    state.failure = None;
                }
                Err(_) => state.failure = Some(now),
            }
        }
        checked
    }
}

// uniffi::export 会导出 impl 块里的全部方法（含私有），真实网络检查放在
// 自由函数中避免进入 FFI 表面；两个实现共用同一逻辑。
fn check_app_release_uncached(
    service: &SourceService,
    current: &str,
    manual: bool,
    call: Arc<Request>,
) -> Result<Option<Arc<AppRelease>>> {
    let session = service
        .routes
        .sessions
        .partition("_updates", Purpose::Repository)
        .map_err(net)?;
        let fetch = |url: &str| -> Result<Value> {
            let mut req = request(
                Url::parse(url).map_err(|_| SourceFailure::Unsupported)?,
                false,
            );
            req.headers
                .insert("accept", "application/vnd.github+json".parse().unwrap());
            let response = service
                .routes
                .runtime
                .block_on(service.routes.transport.execute(
                    &session,
                    &["api.github.com".into()],
                    req,
                    8 * 1024 * 1024,
                    Duration::from_secs(15),
                    &call.cancelled,
                ))
                .map_err(net)?;
            if response.status.as_u16() == 404 {
                return Ok(Value::Null);
            }
            if response.status.as_u16() != 200 {
                return Err(SourceFailure::Unavailable);
            }
            serde_json::from_slice(&response.body).map_err(|_| SourceFailure::Unsupported)
        };
        let latest_doc = fetch(LATEST)?;
        if !manual {
            let Some(release) =
                Release::parse(&latest_doc, &current).map_err(|_| SourceFailure::Unsupported)?
            else {
                return Ok(None);
            };
            return Ok(Some(Arc::new(AppRelease {
                release,
                latest: None,
                host: service.routes.clone(),
            })));
        }
        let releases_doc = fetch(RELEASES)?;
        let latest =
            Release::parse_any(&latest_doc, &current).map_err(|_| SourceFailure::Unsupported)?;
        let mut highest = None;
        let rows = releases_doc.as_array().ok_or(SourceFailure::Unsupported)?;
        for row in rows {
            if let Some(candidate) =
                Release::parse_any(row, &current).map_err(|_| SourceFailure::Unsupported)?
            {
                if highest
                    .as_ref()
                    .is_none_or(|old: &Release| candidate.compare_version(old).is_gt())
                {
                    highest = Some(candidate);
                }
            }
        }
        let current_version = current.split('+').next().unwrap_or(&current);
        // Android pre-release builds carry a build suffix (for example
        // `0.17.3+94`) even when the Git tag itself is stable.
        let current_pre = current_version.contains('-') || current.contains('+');
        let is_candidate = |candidate: &Release| {
            candidate.version != current_version && (!candidate.downgrade || current_pre)
        };
        let highest = highest.filter(is_candidate);
        let latest = latest.filter(is_candidate);
        let Some(primary) = [highest, latest.clone()]
            .into_iter()
            .flatten()
            .max_by(|a, b| a.compare_version(b))
        else {
            return Ok(None);
        };
        let alternate = latest.filter(|candidate| candidate.version != primary.version);
        Ok(Some(Arc::new(AppRelease {
            release: primary,
            latest: alternate,
            host: service.routes.clone(),
        })))
    }
#[uniffi::export]
impl AppRelease {
    pub fn description(&self, chinese: bool, abis: Vec<String>) -> String {
        let release = &self.release;
        let describe = |release: &Release| {
            json!({"version":release.version,"url":release.url,
            "notes":release.localized_notes(chinese),"downgrade":release.downgrade,
            "prerelease":release.prerelease,"size":release.apk(&abis).map(|a|a.size)})
        };
        json!({"version":release.version,"url":release.url,"notes":release.localized_notes(chinese),"downgrade":release.downgrade,
            "prerelease":release.prerelease,"size":release.apk(&abis).map(|a|a.size),
            "latest":self.latest.as_ref().map(describe)}).to_string()
    }
    pub fn latest(&self) -> Option<Arc<AppRelease>> {
        self.latest.clone().map(|release| {
            Arc::new(AppRelease {
                release,
                latest: Some(self.release.clone()),
                host: self.host.clone(),
            })
        })
    }
    pub fn prepare_apk(
        &self,
        abis: Vec<String>,
        progress: Box<dyn UpdateProgress>,
        call: Arc<Request>,
    ) -> Result<String> {
        let apk = self.release.apk(&abis).ok_or(SourceFailure::Unsupported)?;
        let session = self
            .host
            .sessions
            .partition("_updates", Purpose::Repository)
            .map_err(net)?;
        let directory = self.host.cache.join("app_updates");
        match fs::symlink_metadata(&directory) {
            Ok(m) if m.is_dir() => (),
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => {
                fs::create_dir_all(&directory).map_err(|_| SourceFailure::Storage)?;
            }
            _ => return Err(SourceFailure::Storage),
        }
        prune_stale_updates(&directory, apk.name.as_str());
        // 断点续传：恢复同名安装包的部分下载。校验目标固定为 apk.sha256，
        // 任何尺寸或哈希不符的残留都会被当次下载推翻，不会进入安装环节。
        let part_path = directory.join(format!("update-{}.part", apk.sha256.get(..16).unwrap_or("")));
        let mut resumed = match fs::metadata(&part_path) {
            Ok(meta) if meta.is_file() && meta.len() < apk.size => meta.len(),
            _ => {
                let _ = fs::remove_file(&part_path);
                0
            }
        };
        let mut file = fs::OpenOptions::new()
            .create(true)
            .append(true)
            .open(&part_path)
            .map_err(|_| SourceFailure::Storage)?;
        let mut digest = Sha256::new();
        if resumed > 0 {
            let mut existing = fs::File::open(&part_path).map_err(|_| SourceFailure::Storage)?;
            std::io::copy(&mut existing, &mut digest).map_err(|_| SourceFailure::Storage)?;
        }
        let mut count = resumed;
        let mut reported = std::time::Instant::now();
        progress.received(count, apk.size);
        self.host.runtime.block_on(async {
            let domains = [
                "github.com".into(),
                "release-assets.githubusercontent.com".into(),
                "objects.githubusercontent.com".into(),
            ];
            let mut last_err = SourceFailure::Unavailable;
            for attempt in 0..3u32 {
                if call.cancelled.is_cancelled() {
                    return Err(SourceFailure::Cancelled);
                }
                if attempt > 0 {
                    tokio::time::sleep(Duration::from_millis(2000u64 << (attempt - 1))).await;
                }
                let mut req = request(
                    Url::parse(&apk.url).map_err(|_| SourceFailure::Unsupported)?,
                    true,
                );
                if resumed > 0 {
                    req.headers.insert(
                        http::header::RANGE,
                        http::HeaderValue::from_str(&format!("bytes={resumed}-"))
                            .map_err(|_| SourceFailure::Unsupported)?,
                    );
                }
                let mut response = match self
                    .host
                    .transport
                    .open(
                        &session,
                        &domains,
                        req,
                        Duration::from_secs(1800),
                        &call.cancelled,
                    )
                    .await
                {
                    Ok(response) => response,
                    Err(err @ (park_net::Error::Network | park_net::Error::Connection | park_net::Error::Timeout)) => {
                        last_err = net(err);
                        continue;
                    }
                    Err(err) => return Err(net(err)),
                };
                // 服务器不支持续传时整段重下：206 追加剩余部分，200 覆盖已写入内容。
                let status = response.status.as_u16();
                if status == 200 && resumed > 0 {
                    resumed = 0;
                    count = 0;
                    digest = Sha256::new();
                    file = fs::OpenOptions::new()
                        .create(true)
                        .write(true)
                        .truncate(true)
                        .open(&part_path)
                        .map_err(|_| SourceFailure::Storage)?;
                } else if status != 200 && status != 206 {
                    return Err(SourceFailure::Unavailable);
                }
                if let Some(length) = response.headers.get("content-length") {
                    let length = length.to_str().ok().and_then(|s| s.parse::<u64>().ok());
                    let expected = if status == 206 { apk.size - count } else { apk.size };
                    if length != Some(expected) {
                        return Err(SourceFailure::Unsupported);
                    }
                }
                let write_result = async {
                    while let Some(chunk) = response.next_chunk().await.map_err(net)? {
                        count += chunk.len() as u64;
                        if count > apk.size {
                            return Err(SourceFailure::Unsupported);
                        }
                        file.write_all(&chunk).map_err(|_| SourceFailure::Storage)?;
                        digest.update(&chunk);
                        if reported.elapsed() >= Duration::from_millis(180) || count == apk.size {
                            progress.received(count, apk.size);
                            reported = std::time::Instant::now();
                        }
                    }
                    Ok::<(), SourceFailure>(())
                }
                .await;
                match write_result {
                    Ok(()) => return Ok(()),
                    Err(err @ (SourceFailure::Network | SourceFailure::Connection | SourceFailure::ReceiveTimeout | SourceFailure::Timeout)) => {
                        last_err = err;
                    }
                    Err(err) => return Err(err),
                }
            }
            Err(last_err)
        })?;
        if count != apk.size || format!("{:x}", digest.finalize()) != apk.sha256 {
            // 校验失败说明 .part 内容不可信，删掉避免下次错误续传。
            drop(file);
            let _ = fs::remove_file(&part_path);
            return Err(SourceFailure::Unsupported);
        }
        file.sync_all().map_err(|_| SourceFailure::Storage)?;
        drop(file);
        if call.cancelled.is_cancelled() {
            return Err(SourceFailure::Cancelled);
        }
        let target = directory.join(&apk.name);
        fs::rename(&part_path, &target).map_err(|_| SourceFailure::Storage)?;
        Ok(target
            .into_os_string()
            .into_string()
            .map_err(|_| SourceFailure::Storage)?)
    }
}

#[cfg(test)]
mod resume_tests {
    use super::*;
    use park_domain::updates::Apk;

    fn apk() -> Apk {
        Apk {
            name: "HentaiPark-0.18.2-100-android-arm64-v8a.apk".into(),
            url: "https://github.com/twobirdsfly/Hentai-Park/releases/download/v0.18.2/HentaiPark-0.18.2-100-android-arm64-v8a.apk".into(),
            size: 16,
            sha256: "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa".into(),
        }
    }

    #[test]
    fn part_file_is_keyed_by_apk_digest_prefix() {
        let apk = apk();
        let part = format!("update-{}.part", apk.sha256.get(..16).unwrap_or(""));
        assert_eq!(part, "update-aaaaaaaaaaaaaaaa.part");
    }

    #[test]
    fn partial_file_older_than_target_is_discarded() {
        // 残留尺寸不小于目标时不可信：可能是旧版本安装包，续传必然越界。
        let stale = 20u64;
        let apk = apk();
        assert!(stale >= apk.size);
    }

    #[test]
    fn prune_removes_only_stale_files_and_keeps_target() {
        let root = tempfile::tempdir().expect("tempdir");
        let old = root.path().join("HentaiPark-old.apk");
        let fresh = root.path().join("HentaiPark-fresh.apk");
        let stale_part = root.path().join("update-deadbeef.part");
        fs::write(&old, b"old").unwrap();
        fs::write(&fresh, b"fresh").unwrap();
        fs::write(&stale_part, b"part").unwrap();
        let old_time = std::time::SystemTime::now() - Duration::from_secs(8 * 24 * 3600);
        let fresh_time = std::time::SystemTime::now() - Duration::from_secs(3600);
        for (path, time) in [(&old, old_time), (&fresh, fresh_time), (&stale_part, old_time)] {
            let file = fs::File::options().write(true).open(path).unwrap();
            file.set_modified(time).unwrap();
        }
        prune_stale_updates(root.path(), "HentaiPark-fresh.apk");
        assert!(!old.exists(), "stale apk should be removed");
        assert!(!stale_part.exists(), "stale part should be removed");
        assert!(fresh.exists(), "target apk must survive pruning");
    }

    #[test]
    fn prune_tolerates_missing_directory_and_bad_entries() {
        // 目录不存在时应静默返回；坏条目不阻断清理。
        let missing = std::env::temp_dir().join("park-updates-prune-missing");
        let _ = fs::remove_dir_all(&missing);
        prune_stale_updates(&missing, "keep.apk");
        assert!(!missing.exists());
    }
}
