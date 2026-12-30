//! Temporary portal capture for KDE's privacy screen. Keep the DRM capturer and
//! its input geometry alive so cancellation and exit need no display rebuild.
use super::drm_capturer;
use crate::{platform::linux, privacy_mode};
use base::message_proto::DisplayInfo;
use hbb_common::{anyhow::anyhow, bail, tokio::sync::oneshot, ResultType};
use scrap::{
    wayland::{
        capturable::{PixelProvider, Recorder},
        pipewire::{self, PrivacyStream},
    },
    Frame, PixelBuffer, Pixfmt,
};
use std::{
    collections::HashMap,
    io,
    sync::{
        atomic::{AtomicBool, Ordering},
        Arc, Mutex,
    },
    time::Duration,
};

static ACTIVE: Mutex<Option<Arc<Prepared>>> = Mutex::new(None);

// Count actual Wayland capturers, including per-output fallback and rebuilds.
// An enabled DRM preference alone does not tell us what is delivering frames.
static MONITORS: Mutex<(usize, usize)> = Mutex::new((0, 0));

pub(super) enum Monitor {
    Drm,
    PipeWire,
}

impl Monitor {
    pub(super) fn drm() -> Self {
        MONITORS.lock().unwrap().0 += 1;
        Self::Drm
    }

    pub(super) fn pipewire() -> Self {
        MONITORS.lock().unwrap().1 += 1;
        Self::PipeWire
    }
}

impl Drop for Monitor {
    fn drop(&mut self) {
        let mut counts = MONITORS.lock().unwrap();
        match self {
            Self::Drm => counts.0 -= 1,
            Self::PipeWire => counts.1 -= 1,
        }
    }
}

pub(crate) fn needs_portal() -> bool {
    let (drm, pipewire) = *MONITORS.lock().unwrap();
    drm > 0 || (pipewire == 0 && linux::drm_capture_enabled())
}

pub struct Prepared {
    streams: HashMap<(i32, i32), Mutex<PrivacyStream>>,
    failed: AtomicBool,
}

const SELECT_ALL: &str = "Select each connected monitor separately in KDE screen sharing.";

fn assign(
    displays: &[DisplayInfo],
    sources: &[(Option<(i32, i32)>, (usize, usize))],
) -> ResultType<Vec<(i32, i32)>> {
    if displays.is_empty() || displays.len() != sources.len() {
        bail!(SELECT_ALL);
    }
    let mut origins = Vec::new();
    for &(position, size) in sources {
        // KDE can omit positions. Never guess between equal-size outputs.
        let mut matches = displays.iter().filter(|d| {
            (d.width as usize, d.height as usize) == size
                && position.map_or(true, |p| p == (d.x, d.y))
        });
        let display = matches.next().ok_or_else(|| anyhow!(SELECT_ALL))?;
        let origin = (display.x, display.y);
        if matches.next().is_some() || origins.contains(&origin) {
            bail!("Cannot identify each shared monitor unambiguously");
        }
        origins.push(origin);
    }
    Ok(origins)
}

pub fn prepare() -> ResultType<Option<oneshot::Receiver<ResultType<Option<Prepared>>>>> {
    if !needs_portal()
        || !privacy_mode::is_privacy_mode_supported()
        || privacy_mode::is_in_privacy_mode()
    {
        return Ok(None);
    }
    let (tx, rx) = oneshot::channel();
    std::thread::Builder::new()
        .name("privacy-portal".into())
        .spawn(move || {
            let result = (|| {
                // A restore token can only be consumed once, even if two peers
                // request privacy mode before either portal dialog completes.
                static REQUEST: Mutex<()> = Mutex::new(());
                let _request = REQUEST
                    .try_lock()
                    .map_err(|_| anyhow!("Screen sharing request in progress"))?;
                let streams = pipewire::request_privacy_streams(|| tx.is_closed())?;
                let mut displays = drm_capturer::get_display_infos()
                    .ok_or_else(|| anyhow!("DRM display layout unavailable"))?;
                displays.retain(|d| d.online);
                Prepared::new(&displays, streams).map(Some)
            })();
            // A disconnected or cancelled peer no longer needs the session.
            let _ = tx.send(result);
        })?;
    Ok(Some(rx))
}

impl Prepared {
    fn new(displays: &[DisplayInfo], streams: Vec<PrivacyStream>) -> ResultType<Self> {
        let sources = streams
            .iter()
            .map(|s| (s.position, s.size))
            .collect::<Vec<_>>();
        let origins = assign(displays, &sources).map_err(|err| {
            // Do not keep silently restoring an unusable selection.
            pipewire::forget_privacy_selection();
            err
        })?;
        Ok(Self {
            streams: origins
                .into_iter()
                .zip(streams.into_iter().map(Mutex::new))
                .collect(),
            failed: AtomicBool::new(false),
        })
    }

    pub fn stream(&self, origin: (i32, i32)) -> Option<std::sync::MutexGuard<'_, PrivacyStream>> {
        self.streams.get(&origin).map(|s| s.lock().unwrap())
    }

    pub fn frame<'a>(
        &self,
        stream: Option<&'a mut PrivacyStream>,
        size: (usize, usize),
        timeout: Duration,
    ) -> io::Result<Frame<'a>> {
        if let Some(stream) = stream {
            if stream.ended() {
                self.failed.store(true, Ordering::Release);
                return Err(io::ErrorKind::WouldBlock.into());
            }
            let pixels = stream.recorder.capture(timeout.as_millis() as u64);
            match pixels {
                Ok(PixelProvider::NONE) => return Err(io::ErrorKind::WouldBlock.into()),
                Ok(PixelProvider::BGR0(w, h, data)) if (w, h) == size => {
                    return Ok(Frame::PixelBuffer(PixelBuffer::new(
                        data,
                        Pixfmt::BGRA,
                        w,
                        h,
                    )))
                }
                Ok(PixelProvider::RGB0(w, h, data)) if (w, h) == size => {
                    return Ok(Frame::PixelBuffer(PixelBuffer::new(
                        data,
                        Pixfmt::RGBA,
                        w,
                        h,
                    )))
                }
                _ => {}
            }
        }
        // The connection timer removes the cover and notifies the owner.
        self.failed.store(true, Ordering::Release);
        Err(io::ErrorKind::WouldBlock.into())
    }
}

pub fn active() -> Option<Arc<Prepared>> {
    ACTIVE.lock().unwrap().clone()
}

pub fn start(streams: Prepared) {
    *ACTIVE.lock().unwrap() = Some(Arc::new(streams));
}

pub fn stop() {
    if let Some(streams) = ACTIVE.lock().unwrap().take() {
        std::thread::spawn(move || drop(streams));
    }
}

pub fn lost() -> bool {
    match active() {
        Some(session) => {
            session.failed.load(Ordering::Acquire)
                || session
                    .streams
                    .values()
                    .any(|s| s.try_lock().map_or(false, |s| s.ended()))
        }
        None => MONITORS.lock().unwrap().0 > 0,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn display(x: i32, width: i32, height: i32) -> DisplayInfo {
        DisplayInfo {
            x,
            width,
            height,
            online: true,
            ..Default::default()
        }
    }

    #[test]
    fn privacy_reuses_pipewire_after_drm_fallback() {
        let fallback = Monitor::pipewire();
        assert!(!needs_portal());
        assert!(!lost());
        {
            let _other = Monitor::drm();
            assert!(needs_portal());
        }
        assert!(!needs_portal());
        drop(fallback);
    }

    #[test]
    fn maps_reversed_sources_and_rejects_partial_or_combined_selection() {
        let monitors = [display(1280, 1920, 1080), display(0, 1280, 800)];
        let sources = [(None, (1280, 800)), (None, (1920, 1080))];
        assert_eq!(assign(&monitors, &sources).unwrap(), [(0, 0), (1280, 0)]);
        assert!(assign(&monitors, &sources[..1]).is_err());
        assert!(assign(&monitors, &[(None, (3200, 1080))]).is_err());
        assert!(assign(&monitors, &[sources[0], sources[0]]).is_err());
    }

    #[test]
    fn equal_size_monitors_require_positions() {
        let monitors = [display(-1280, 1280, 800), display(0, 1280, 800)];
        let size = (1280, 800);
        assert!(assign(&monitors, &[(None, size); 2]).is_err());
        assert_eq!(
            assign(&monitors, &[(Some((0, 0)), size), (Some((-1280, 0)), size)]).unwrap(),
            [(0, 0), (-1280, 0)]
        );
    }

    #[test]
    #[ignore = "Requires an isolated KWin, two changing green 1280x800 outputs and test portal"]
    fn portal_restore_and_cover() -> ResultType<()> {
        use crate::privacy_mode::{linux::KdePrivacy, PrivacyMode};
        use scrap::TraitPixelBuffer;
        assert_eq!(std::env::var("RUSTDESK_TEST_PORTAL").as_deref(), Ok("1"));
        assert!(linux::drm_capture_enabled());
        assert!(!pipewire::has_privacy_selection());
        let mut mode = KdePrivacy::default();
        let displays = [display(0, 1280, 800), display(1280, 1280, 800)];
        for attempt in 0..2 {
            let streams = pipewire::request_privacy_streams(|| false)?;
            let prepared = Prepared::new(&displays, streams)?;
            assert!(pipewire::has_privacy_selection());
            assert!(!pipewire::has_restore_token());
            assert!(mode.turn_on_privacy(11, Some(prepared))?);
            std::thread::sleep(Duration::from_millis(400));
            assert!(!mode.privacy_screen_lost());
            for display in &displays {
                let capture = active().unwrap();
                let mut stream = capture.stream((display.x, 0)).unwrap();
                let mut previous = Vec::new();
                for _ in 0..2 {
                    let Frame::PixelBuffer(frame) =
                        capture.frame(Some(&mut stream), (1280, 800), Duration::from_secs(2))?
                    else {
                        panic!("Expected pixels")
                    };
                    assert!(frame.data()[1] > 100);
                    assert!(frame.data() != previous);
                    previous = frame.data().to_vec();
                }
            }
            if attempt == 0 {
                mode.turn_off_privacy(11, None)?;
            } else {
                // A missing output must end privacy, never capture the cover via DRM.
                let capture = active().unwrap();
                assert!(capture.frame(None, (1280, 800), Duration::ZERO).is_err());
                assert!(mode.privacy_screen_lost());
            }
            assert!(active().is_none());
            std::thread::sleep(Duration::from_millis(400));
        }
        pipewire::forget_privacy_selection();
        assert!(!pipewire::has_privacy_selection());
        Ok(())
    }
}
