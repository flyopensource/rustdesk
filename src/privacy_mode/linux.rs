use super::{PrivacyMode, PrivacyModeState};
use crate::platform::linux;
#[cfg(feature = "drm")]
use crate::server::privacy_capture;
use hbb_common::{bail, ResultType};
use std::{
    io::{Read, Write},
    os::{fd::OwnedFd, unix::net::UnixStream},
    process::{Child, Command, Stdio},
    time::Duration,
};

pub const IMPL: &str = "privacy_mode_impl_kde";

pub fn is_kde_wayland() -> bool {
    !linux::is_root() && linux::current_is_wayland() && base::platform::linux::is_kde_session()
}

fn helper() -> Command {
    let mut command = Command::new("/usr/bin/python3");
    command.args([
        "-I",
        "-c",
        include_str!("kde.py"),
        include_str!("PrivacyScreen.qml"),
    ]);
    command
}

pub fn supported() -> bool {
    if !is_kde_wayland() {
        return false;
    }
    match helper().arg("--check").status() {
        Ok(status) if status.success() => true,
        result => {
            hbb_common::log::warn!(
                "KDE privacy unavailable ({result:?}). Check Python 3, PyQt6 QtQuick, Qt Wayland and KDE LayerShell."
            );
            false
        }
    }
}

#[derive(Default)]
pub struct KdePrivacy {
    session: Option<(i32, Child, UnixStream)>,
    // Keep other logins out until the helper has confirmed the desktop lock.
    locking: Option<(i32, std::thread::JoinHandle<()>)>,
}

impl KdePrivacy {
    fn finish(&mut self, lock: bool) {
        let Some((owner, mut child, mut channel)) = self.session.take() else {
            return;
        };
        // Explicit dismissal is the only non-locking command. EOF also covers
        // an unexpected server exit, without relying on a live parent process.
        if !lock {
            if let Err(err) = channel.write_all(b"Q") {
                hbb_common::log::trace!("Privacy screen already closed: {err}");
            }
        }
        drop(channel);
        #[cfg(feature = "drm")]
        privacy_capture::stop();
        let waiter = std::thread::spawn(move || match child.wait() {
            Ok(status) if status.success() => {}
            Ok(status) => hbb_common::log::warn!("Privacy screen exited with {status}"),
            Err(err) => hbb_common::log::warn!("Privacy screen wait failed: {err}"),
        });
        if lock {
            self.locking = Some((owner, waiter));
        }
    }
}

impl PrivacyMode for KdePrivacy {
    fn is_async_privacy_mode(&self) -> bool {
        true
    }

    fn init(&self) -> ResultType<()> {
        Ok(())
    }

    fn clear(&mut self) {
        self.finish(false);
    }

    fn turn_on_privacy(
        &mut self,
        conn_id: i32,
        #[cfg(feature = "drm")] prepared: Option<privacy_capture::Prepared>,
    ) -> ResultType<bool> {
        if self.check_on_conn_id(conn_id)? {
            return Ok(true);
        }
        if !is_kde_wayland() {
            bail!("Privacy mode requires KDE Wayland");
        }
        #[cfg(feature = "drm")]
        if privacy_capture::needs_portal() && prepared.is_none() {
            bail!("Privacy mode requires a PipeWire screen sharing session");
        }
        let (mut channel, peer) = UnixStream::pair()?;
        channel.set_read_timeout(Some(Duration::from_secs(5)))?;
        let mut child = helper()
            .arg(hbb_common::config::LocalConfig::get_option("lang"))
            .stdin(Stdio::from(OwnedFd::from(peer)))
            .spawn()?;
        #[cfg(feature = "drm")]
        if let Some(streams) = prepared {
            privacy_capture::start(streams);
        }
        let mut ready = [0];
        if channel.read_exact(&mut ready).is_err() || ready != [b'1'] {
            #[cfg(feature = "drm")]
            privacy_capture::stop();
            if let Err(err) = child.kill() {
                hbb_common::log::debug!("Privacy screen already exited: {err}");
            }
            child.wait()?;
            bail!("KWin could not exclude the privacy screen on every display. Check Plasma 6.6, PyQt6 QtQuick and KDE LayerShell.");
        }
        self.session = Some((conn_id, child, channel));
        Ok(true)
    }

    fn turn_off_privacy(
        &mut self,
        conn_id: i32,
        state: Option<PrivacyModeState>,
    ) -> ResultType<()> {
        self.check_off_conn_id(conn_id)?;
        self.finish(matches!(state, Some(PrivacyModeState::OffByPeer)));
        Ok(())
    }

    fn pre_conn_id(&self) -> i32 {
        if let Some((owner, waiter)) = &self.locking {
            if !waiter.is_finished() {
                return *owner;
            }
        }
        self.session.as_ref().map_or(0, |s| s.0)
    }

    fn get_impl_key(&self) -> &str {
        IMPL
    }

    fn privacy_screen_lost(&mut self) -> bool {
        let Some((_, child, _)) = &mut self.session else {
            return false;
        };
        #[cfg(feature = "drm")]
        let lost = privacy_capture::lost();
        #[cfg(not(feature = "drm"))]
        let lost = false;
        if matches!(child.try_wait(), Ok(None)) && !lost {
            return false;
        }
        self.clear();
        true
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    #[ignore = "Requires a private KDE Wayland test session with two virtual outputs"]
    fn kde_privacy_screen_lifecycle() -> ResultType<()> {
        let mut mode = KdePrivacy::default();
        assert!(mode.turn_on_privacy(
            11,
            #[cfg(feature = "drm")]
            None
        )?);
        assert!(!mode.privacy_screen_lost());
        assert!(mode.turn_off_privacy(12, None).is_err());
        assert_eq!(mode.pre_conn_id(), 11);
        mode.turn_off_privacy(11, None)?;
        assert_eq!(mode.pre_conn_id(), 0);
        Ok(())
    }

    #[test]
    #[ignore = "Locks a private virtual KWin instance. Set TEST_KWIN_PID to its process ID"]
    fn disconnect_locks_before_releasing_the_cover() -> ResultType<()> {
        const SAVER: &str = "org.freedesktop.ScreenSaver";
        let expected = std::env::var("TEST_KWIN_PID")?.parse::<u32>()?;
        let bus = dbus::blocking::Connection::new_session()?;
        let dbus = bus.with_proxy(
            "org.freedesktop.DBus",
            "/org/freedesktop/DBus",
            Duration::from_secs(1),
        );
        let (pid,): (u32,) = dbus.method_call(
            "org.freedesktop.DBus",
            "GetConnectionUnixProcessID",
            (SAVER,),
        )?;
        assert_eq!(pid, expected);
        let saver = bus.with_proxy(SAVER, "/ScreenSaver", Duration::from_secs(1));
        let locked = || -> ResultType<bool> {
            let (active,): (bool,) = saver.method_call(SAVER, "GetActive", ())?;
            Ok(active)
        };
        let mut mode = KdePrivacy::default();
        let start = |mode: &mut KdePrivacy| {
            mode.turn_on_privacy(
                11,
                #[cfg(feature = "drm")]
                None,
            )
        };
        assert!(!locked()?);
        assert!(start(&mut mode)?);
        mode.turn_off_privacy(11, None)?;
        std::thread::sleep(Duration::from_millis(300));
        assert!(!locked()?);
        assert!(start(&mut mode)?);
        assert!(mode
            .turn_off_privacy(12, Some(PrivacyModeState::OffByPeer))
            .is_err());
        assert_eq!(mode.pre_conn_id(), 11);
        mode.turn_off_privacy(11, Some(PrivacyModeState::OffByPeer))?;
        let deadline = std::time::Instant::now() + Duration::from_secs(8);
        while mode.pre_conn_id() != 0 && std::time::Instant::now() < deadline {
            std::thread::sleep(Duration::from_millis(50));
        }
        assert!(locked()?);
        assert_eq!(mode.pre_conn_id(), 0);
        Ok(())
    }

    #[cfg(feature = "drm")]
    #[test]
    fn kde_privacy_requires_pipewire() {
        let available = crate::privacy_mode::is_privacy_mode_supported();
        assert_eq!(available, supported());
        assert_eq!(
            crate::privacy_mode::get_supported_privacy_mode_impl()
                .iter()
                .any(|(key, _)| *key == IMPL),
            available
        );
    }
}
