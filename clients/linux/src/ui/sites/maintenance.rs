use super::*;

const VERSION: &str = env!("CARGO_PKG_VERSION");

pub(super) fn batch(shell: Rc<Shell>, entries: &Value) {
    let page = shell.page(&shell.tr("批量操作"), false);
    let actions = row(6);
    page.body.append(&actions);
    let mut choices = Vec::new();
    let all = gtk::CheckButton::with_label(&shell.tr("全选"));
    page.body.append(&all);
    for entry in rows(entries) {
        let key = string(entry, "key");
        let check = gtk::CheckButton::with_label(entry["name"].as_str().unwrap_or(&key));
        page.body.append(&check);
        choices.push((key, check));
    }
    let choices = Rc::new(choices);
    let checks = choices.clone();
    all.connect_toggled(move |all| {
        for (_, item) in checks.iter() {
            item.set_active(all.is_active())
        }
    });
    for (name, action) in [
        ("启用", "enable"),
        ("停用", "disable"),
        ("置顶", "first"),
        ("置底", "last"),
    ] {
        let (shell, page, choices) = (shell.clone(), page.clone(), choices.clone());
        actions.append(&button(&shell.tr(name), move || {
            let keys: Vec<_> = choices
                .iter()
                .filter(|(_, check)| check.is_active())
                .map(|(key, _)| key.clone())
                .collect();
            if keys.is_empty() {
                return;
            }
            let service = shell.app.service.clone();
            act(shell.clone(), page.clone(), move |r| {
                service.edit_plugins(keys, action.into(), None, r)
            });
        }));
    }
}

pub(super) fn installed(shell: Rc<Shell>, entry: Value) {
    let key = string(&entry, "key");
    let page = shell.page(entry["name"].as_str().unwrap_or(&key), false);
    let official = park_storage::plugins::is_official(&entry);
    let origin = shell.tr(if official {
        "内置站点"
    } else {
        "第三方站点"
    });
    page.body.append(&label(&format!(
        "{}  ·  {}  ·  {}",
        origin,
        key,
        string(&entry, "version")
    )));
    if let Some(url) = entry["url"].as_str().and_then(|s| url::Url::parse(s).ok()) {
        page.body.append(&label(url.host_str().unwrap_or_default()));
    }
    let actions: &[(&str, &str)] = if official {
        &[("恢复内置版本", "restore")]
    } else if entry["url"].as_str().is_some_and(|v| !v.is_empty()) {
        &[("检查更新", "update"), ("卸载此站点", "uninstall")]
    } else {
        &[("卸载此站点", "uninstall")]
    };
    for &(title, action) in actions {
        let (s, p, old, source) = (shell.clone(), page.clone(), entry.to_string(), key.clone());
        page.body.append(&button(&shell.tr(title), move || {
            let (service, s, p, old, source) = (
                s.app.service.clone(),
                s.clone(),
                p.clone(),
                old.clone(),
                source.clone(),
            );
            p.scope.clone().run(
                move |request| {
                    let bundled = if action == "restore" {
                        if !park_storage::recovery::valid_key(&source) {
                            return Err("站点返回了无效结果");
                        }
                        let root = crate::app::assets().map_err(|_| "无法读取文件，请重试")?;
                        Some(
                            std::fs::read(root.join("sources").join(format!("{source}.js")))
                                .map_err(|_| "无法读取文件，请重试")?,
                        )
                    } else {
                        None
                    };
                    service
                        .preview_installed_plugin(
                            old,
                            action.into(),
                            bundled,
                            VERSION.into(),
                            request,
                        )
                        .map_err(source_error)
                },
                move |result| review(s, p, result),
            );
        }));
    }
}

pub(super) fn add(shell: Rc<Shell>) {
    let page = shell.page(&shell.tr("添加站点"), false);
    let address = gtk::Entry::new();
    address.set_input_purpose(gtk::InputPurpose::Url);
    page.body.append(&label(
        &shell.tr("输入站点脚本（.js）或站点仓库（index.json）的地址。"),
    ));
    page.body.append(&address);
    let bar = row(8);
    page.body.append(&bar);
    let area = column(6);
    page.body.append(&area);
    for repository in [false, true] {
        let (s, p, field, out) = (shell.clone(), page.clone(), address.clone(), area.clone());
        bar.append(&button(
            if repository { "index.json" } else { ".js" },
            move || {
                let raw = field.text().trim().to_owned();
                if raw.is_empty() {
                    return;
                }
                let (s, p, out) = (s.clone(), p.clone(), out.clone());
                p.scope.cancel();
                loading(&out, &s.app);
                let service = s.app.service.clone();
                if repository {
                    p.scope.clone().run(
                        move |r| parse(&service.plugin_repository(raw, r).map_err(source_error)?),
                        move |result| {
                            clear(&out);
                            match result {
                                Ok(entries) => repository_list(s, p, &out, &entries),
                                Err(e) => out.append(&label(&s.tr(e))),
                            }
                        },
                    );
                } else {
                    p.scope.clone().run(
                        move |r| {
                            service
                                .preview_plugin_url(raw, None, VERSION.into(), r)
                                .map_err(source_error)
                        },
                        move |res| {
                            clear(&out);
                            review(s, p, res);
                        },
                    );
                }
            },
        ));
    }
}

fn repository_category_label(shell: &Shell, category: &str) -> String {
    let key = match category {
        "feed" => "吃瓜",
        "gallery" => "三次元美图",
        "illustration" => "二次元美图",
        "doujin" => "本子",
        "anime" => "里番",
        "jav" => "JAV",
        "adult" => "成人视频",
        "shortvideo" => "短视频",
        "aiDrama" => "AI短剧",
        "recording" => "录播",
        "live" => "直播",
        "asmr" => "音声",
        "novel" => "小说",
        "tavern" => "酒馆",
        "onlineGame" => "在线游戏",
        "game" => "游戏资源",
        "other" => "创作社区",
        other => other,
    };
    shell.tr(key)
}

fn repository_type_label(shell: &Shell, kind: &str) -> String {
    let key = match kind {
        "video" => "视频",
        "comic" => "漫画",
        "novel" => "小说",
        "voice" => "音频",
        "game" => "游戏",
        "tavern" => "酒馆",
        "article" => "文章",
        other => other,
    };
    shell.tr(key)
}

fn repository_list(shell: Rc<Shell>, page: Page, out: &gtk::Box, entries: &Value) {
    if rows(entries).is_empty() {
        out.append(&label(&shell.tr("暂无内容")));
        return;
    }
    let bar = row(8);
    let all = gtk::CheckButton::with_label(&shell.tr("全选"));
    bar.append(&all);
    let install = button(&shell.tr("安装"), || {});
    bar.append(&install);
    out.append(&bar);
    let mut picked: Vec<(Arc<Value>, gtk::CheckButton)> = Vec::new();
    for entry in rows(entries) {
        let (shell, page, entry) = (shell.clone(), page.clone(), entry.clone());
        let line = row(8);
        let check = gtk::CheckButton::new();
        line.append(&check);
        let info = column(2);
        info.set_hexpand(true);
        let name = string(&entry, "name");
        info.append(&label(if name.is_empty() {
            entry["key"].as_str().unwrap_or_default()
        } else {
            &name
        }));
        let mut meta = Vec::new();
        if let Some(cat) = entry["category"].as_str().filter(|s| !s.is_empty()) {
            meta.push(repository_category_label(&shell, cat));
        }
        if let Some(ver) = entry["version"].as_str().filter(|s| !s.is_empty()) {
            meta.push(format!("v{ver}"));
        }
        if let Some(kind) = entry["type"].as_str().filter(|s| !s.is_empty()) {
            meta.push(repository_type_label(&shell, kind));
        }
        if entry["linkVersion"].is_string() {
            meta.push(shell.tr("已安装"));
        }
        if !meta.is_empty() {
            info.append(&dim_label(&meta.join(" · ")));
        }
        if let Some(desc) = entry["description"].as_str().filter(|s| !s.is_empty()) {
            info.append(&dim_label(desc));
        }
        line.append(&info);
        if entry["linkVersion"].is_string() {
            let (s, p, key, repo) = (
                shell.clone(),
                page.clone(),
                string(&entry, "key"),
                string(&entry, "repositoryUrl"),
            );
            line.append(&button(
                &s.tr("关联已安装站点并检查更新"),
                move || {
                    let (service, key, repo, s, p) = (
                        s.app.service.clone(),
                        key.clone(),
                        repo.clone(),
                        s.clone(),
                        p.clone(),
                    );
                    p.scope.clone().run(
                        move |r| {
                            service
                                .link_plugin_repository(repo, vec![key], r)
                                .map_err(source_error)
                        },
                        move |result| match result {
                            Ok(()) => updates(s, p),
                            Err(e) => p.body.prepend(&label(&s.tr(e))),
                        },
                    );
                },
            ));
        }
        let (s, p, only) = (shell.clone(), page.clone(), entry.clone());
        line.append(&button(&shell.tr("安装"), move || {
            let (service, s, p, entry) = (
                s.app.service.clone(),
                s.clone(),
                p.clone(),
                only.clone(),
            );
            p.scope.clone().run(
                move |r| {
                    service
                        .preview_repository_plugin(
                            string(&entry, "url"),
                            entry["sha256"].as_str().map(str::to_owned),
                            Some(string(&entry, "repositoryUrl")),
                            entry["key"].as_str().map(str::to_owned),
                            VERSION.into(),
                            r,
                        )
                        .map_err(source_error)
                },
                move |res| review(s, p, res),
            );
        }));
        out.append(&line);
        picked.push((Arc::new(entry), check));
    }
    let checks = picked.clone();
    all.connect_toggled(move |all| {
        for (_, check) in &checks {
            check.set_active(all.is_active());
        }
    });
    let busy = Rc::new(Cell::new(false));
    install.connect_clicked(move |button| {
        if busy.get() {
            return;
        }
        let chosen: Vec<_> = picked
            .iter()
            .filter(|(_, check)| check.is_active())
            .map(|(entry, _)| entry.clone())
            .collect();
        if chosen.is_empty() {
            return;
        }
        busy.set(true);
        let restore = Rc::new({
            let button = button.clone();
            move || button.set_sensitive(true)
        });
        install_selected(shell.clone(), page.clone(), chosen, restore);
    });
}

fn install_selected(
    shell: Rc<Shell>,
    page: Page,
    chosen: Vec<Arc<Value>>,
    restore: Rc<dyn Fn()>,
) {
    page.body.set_sensitive(false);
    let service = shell.app.service.clone();
    page.scope.clone().run(
        move |r| {
            let mut offers = Vec::new();
            for entry in &chosen {
                offers.push(
                    service
                        .preview_repository_plugin(
                            string(entry, "url"),
                            entry["sha256"].as_str().map(str::to_owned),
                            Some(string(entry, "repositoryUrl")),
                            entry["key"].as_str().map(str::to_owned),
                            VERSION.into(),
                            r.clone(),
                        )
                        .map_err(source_error)?,
                );
            }
            Ok(offers)
        },
        move |result| {
            page.body.set_sensitive(true);
            restore();
            let offers = match result {
                Ok(offers) => offers,
                Err(e) => {
                    page.body.prepend(&label(&shell.tr(e)));
                    return;
                }
            };
            review_many(shell, page, offers);
        },
    );
}

fn review_many(shell: Rc<Shell>, page: Page, offers: Vec<Arc<PluginOffer>>) {
    let dialog = gtk::Dialog::builder()
        .title(&format!("{} ({})", shell.tr("安装"), offers.len()))
        .transient_for(&shell.window)
        .destroy_with_parent(true)
        .modal(true)
        .build();
    dialog.add_button(&shell.tr("取消"), gtk::ResponseType::Cancel);
    dialog.add_button(&shell.tr("安装"), gtk::ResponseType::Accept);
    let area = dialog.content_area();
    margins(&area, 16);
    area.append(&label(&shell.tr("确认前请核对插件来源和版本。")));
    area.append(&label(&shell.tr(
        "站点脚本会以你的身份访问上述站点。只安装你信任的来源。",
    )));
    for offer in &offers {
        let Ok(data) = parse(&offer.description()) else {
            continue;
        };
        let m = &data["manifest"];
        let mut line = format!("{}   {}", string(m, "name"), string(m, "version"));
        for (field, value) in [
            ("category", m["category"].as_str()),
            ("type", m["type"].as_str()),
        ] {
            if let Some(value) = value.filter(|s| !s.is_empty()) {
                let name = if field == "category" {
                    repository_category_label(&shell, value)
                } else {
                    repository_type_label(&shell, value)
                };
                line.push_str(&format!(" · {name}"));
            }
        }
        area.append(&label(&line));
        if let Some(desc) = m["description"].as_str().filter(|s| !s.is_empty()) {
            area.append(&dim_label(desc));
        }
        if let Some(host) = data["url"]
            .as_str()
            .and_then(|url| url::Url::parse(url).ok())
            .and_then(|u| u.host_str().map(str::to_owned))
        {
            area.append(&dim_label(&host));
        }
    }
    dialog.connect_response(move |d, response| {
        d.close();
        if response != gtk::ResponseType::Accept {
            return;
        }
        let (service, host, offers) = (
            shell.app.service.clone(),
            shell.app.browser.clone(),
            offers.clone(),
        );
        act(shell.clone(), page.clone(), move |r| {
            for offer in &offers {
                service.confirm_plugin(offer.clone(), Box::new(host.clone()), r.clone())?;
            }
            Ok(())
        });
    });
    dialog.present();
}
