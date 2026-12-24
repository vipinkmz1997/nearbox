use std::collections::VecDeque;
use std::time::{Duration, Instant};

use crate::{Direction, Event, EventTx, Progress};

/// Rate-limited progress reporting with a sliding-window speed estimate.
pub struct Meter {
    pub transfer_id: String,
    pub direction: Direction,
    pub bytes_total: u64,
    pub files_total: usize,
    /// Bytes transferred in this session (drives the speed estimate).
    pub bytes_done: u64,
    /// Bytes the receiver already had (resumed), counted as done but not as speed.
    pub base: u64,
    pub files_done: usize,
    pub current_file: String,
    pub started: Instant,
    last_emit: Instant,
    samples: VecDeque<(Instant, u64)>,
    tx: Option<EventTx>,
}

const WINDOW: Duration = Duration::from_millis(2000);
const EVERY: Duration = Duration::from_millis(100);

impl Meter {
    pub fn new(transfer_id: &str, direction: Direction, bytes_total: u64, files_total: usize, tx: Option<EventTx>) -> Self {
        let now = Instant::now();
        let mut samples = VecDeque::new();
        samples.push_back((now, 0));
        Meter {
            transfer_id: transfer_id.to_string(),
            direction,
            bytes_total,
            files_total,
            bytes_done: 0,
            base: 0,
            files_done: 0,
            current_file: String::new(),
            started: now,
            last_emit: now - EVERY,
            samples,
            tx,
        }
    }

    pub fn add(&mut self, n: u64) {
        self.bytes_done += n;
        self.maybe_emit(false);
    }

    /// Count bytes that are already present (resume) without affecting speed.
    pub fn skip(&mut self, n: u64) {
        self.base += n;
    }

    /// Undo an earlier `skip` (the resume point turned out to be invalid).
    pub fn unskip(&mut self, n: u64) {
        self.base = self.base.saturating_sub(n);
    }

    pub fn done(&self) -> u64 {
        self.base + self.bytes_done
    }

    pub fn speed(&self) -> f64 {
        let (Some(first), Some(last)) = (self.samples.front(), self.samples.back()) else { return 0.0 };
        let dt = last.0.duration_since(first.0).as_secs_f64();
        if dt < 0.2 {
            let total = self.started.elapsed().as_secs_f64();
            return if total > 0.0 { self.bytes_done as f64 / total } else { 0.0 };
        }
        (last.1 - first.1) as f64 / dt
    }

    pub fn maybe_emit(&mut self, force: bool) {
        let now = Instant::now();
        if !force && now.duration_since(self.last_emit) < EVERY {
            return;
        }
        self.last_emit = now;
        self.samples.push_back((now, self.bytes_done));
        while self.samples.len() > 2 && now.duration_since(self.samples[0].0) > WINDOW {
            self.samples.pop_front();
        }
        if let Some(tx) = &self.tx {
            let _ = tx.send(Event::Progress(Progress {
                transfer_id: self.transfer_id.clone(),
                direction: self.direction,
                bytes_done: self.base + self.bytes_done,
                bytes_total: self.bytes_total,
                files_done: self.files_done,
                files_total: self.files_total,
                current_file: self.current_file.clone(),
                speed_bps: self.speed(),
            }));
        }
    }

    pub fn elapsed_ms(&self) -> u64 {
        self.started.elapsed().as_millis() as u64
    }
}
