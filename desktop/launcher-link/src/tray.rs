use crate::state::State;
use anyhow::Result;
use std::{process::Command, sync::Arc};
use tray_icon::{
    Icon, TrayIconBuilder,
    menu::{Menu, MenuEvent, MenuItem, Submenu},
};
use winit::{
    application::ApplicationHandler,
    event::WindowEvent,
    event_loop::{ActiveEventLoop, EventLoop},
    window::WindowId,
};

enum Event {
    Menu(MenuEvent),
    Updated,
}

struct Tray {
    state: Arc<State>,
    proxy: winit::event_loop::EventLoopProxy<Event>,
    icon: Option<tray_icon::TrayIcon>,
}

impl Tray {
    fn refresh(&self) -> Result<()> {
        let menu = Menu::new();
        menu.append(&MenuItem::with_id("search", "搜索设备", true, None))?;
        let devices = Submenu::new("设备列表", true);
        for (id, label, paired) in self.state.rows() {
            devices.append(&MenuItem::with_id(
                format!("{}:{id}", if paired { "device" } else { "pair" }),
                label,
                true,
                None,
            ))?;
        }
        if devices.items().is_empty() {
            devices.append(&MenuItem::new("暂无设备", false, None))?;
        }
        menu.append(&devices)?;
        menu.append(&MenuItem::with_id("pair", "从剪贴板配对", true, None))?;
        menu.append(&MenuItem::with_id("copy", "复制 MCP 配置", true, None))?;
        menu.append(&MenuItem::with_id("logs", "打开日志目录", true, None))?;
        menu.append(&MenuItem::with_id("exit", "退出", true, None))?;
        if let Some(icon) = &self.icon {
            icon.set_menu(Some(Box::new(menu)));
        }
        Ok(())
    }

    fn background(&self, action: impl FnOnce(Arc<State>) -> Result<()> + Send + 'static) {
        let state = self.state.clone();
        let proxy = self.proxy.clone();
        std::thread::spawn(move || {
            if let Err(error) = action(state.clone()) {
                state.log(&format!("{error:#}"));
            }
            let _ = proxy.send_event(Event::Updated);
        });
    }
}

impl ApplicationHandler<Event> for Tray {
    fn resumed(&mut self, event_loop: &ActiveEventLoop) {
        if self.icon.is_some() {
            return;
        }
        let result = (|| -> Result<_> {
            let mut rgba = Vec::new();
            for y in 0..32 {
                for x in 0..32 {
                    let frame = (7..25).contains(&x) && (3..29).contains(&y);
                    let screen = (10..22).contains(&x) && (7..24).contains(&y);
                    rgba.extend(if screen {
                        [79, 186, 162, 255]
                    } else if frame {
                        [20, 55, 66, 255]
                    } else {
                        [0, 0, 0, 0]
                    });
                }
            }
            Ok(TrayIconBuilder::new()
                .with_tooltip("Launcher Link")
                .with_icon(Icon::from_rgba(rgba, 32, 32)?)
                .build()?)
        })();
        match result {
            Ok(icon) => {
                self.icon = Some(icon);
                let _ = self.refresh();
                self.background(|state| state.search());
            }
            Err(error) => {
                self.state.log(&format!("{error:#}"));
                event_loop.exit();
            }
        }
    }

    fn window_event(&mut self, _: &ActiveEventLoop, _: WindowId, _: WindowEvent) {}

    fn user_event(&mut self, event_loop: &ActiveEventLoop, event: Event) {
        let Event::Menu(event) = event else {
            let _ = self.refresh();
            return;
        };
        let id = event.id.as_ref();
        match id {
            "exit" => event_loop.exit(),
            "search" => self.background(|state| state.search()),
            "logs" => {
                let _ = Command::new("explorer.exe")
                    .arg(self.state.folder.join("logs"))
                    .spawn();
            }
            "copy" => {
                let result = (|| -> Result<()> {
                    let executable = std::env::current_exe()?;
                    let config = format!(
                        "[mcp_servers.launcher_link]\ncommand = {}\nargs = [\"mcp\"]\n",
                        serde_json::to_string(&executable)?
                    );
                    arboard::Clipboard::new()?.set_text(config)?;
                    Ok(())
                })();
                if let Err(error) = result {
                    self.state.log(&format!("{error:#}"));
                }
            }
            "pair" | _ if id == "pair" || id.starts_with("pair:") => {
                let result =
                    arboard::Clipboard::new().and_then(|mut clipboard| clipboard.get_text());
                match result {
                    Ok(text) => {
                        self.background(move |state| state.pair(serde_json::from_str(&text)?))
                    }
                    Err(error) => self.state.log(&error.to_string()),
                }
            }
            _ => {
                if let Some(id) = id.strip_prefix("device:") {
                    let id = id.to_owned();
                    self.background(move |state| state.toggle(&id));
                }
            }
        }
    }
}

pub fn run(state: Arc<State>) -> Result<()> {
    let event_loop = EventLoop::<Event>::with_user_event().build()?;
    let proxy = event_loop.create_proxy();
    let menu_proxy = proxy.clone();
    MenuEvent::set_event_handler(Some(Arc::new(move |event| {
        let _ = menu_proxy.send_event(Event::Menu(event));
    })));
    event_loop.run_app(&mut Tray {
        state,
        proxy,
        icon: None,
    })?;
    Ok(())
}
