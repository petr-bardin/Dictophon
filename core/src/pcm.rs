//! Streaming, linear-phase conversion of interleaved Android PCM to mono.
//! Keep the sampling clock and the filter history across decoder buffer boundaries.
use std::f64::consts::PI;

const HZ: usize = 16_000;
const PHASES: usize = 512;

pub struct Converter {
    channels: usize,
    rate: usize,
    output_rate: usize,
    radius: usize,
    bank: Vec<Vec<f32>>,
    samples: Vec<f32>,
    // Position of the next output frame in source frames * output_rate, relative to
    // samples[radius]. Rebased on every push, even on 32-bit targets.
    next: usize,
}

impl Converter {
    pub fn new(rate: i32, channels: i32) -> Result<Self, String> {
        Self::to_rate(rate, channels, HZ)
    }

    pub fn to_rate(rate: i32, channels: i32, output_rate: usize) -> Result<Self, String> {
        if !(8_000..=96_000).contains(&rate) || !matches!(channels, 1 | 2) {
            return Err("Нужен звук от 8 до 96 кГц, моно или стерео".into());
        }
        let rate = rate as usize;
        let scale = (output_rate as f64 / rate as f64).min(1.0);
        let radius = if rate == output_rate {
            0
        } else {
            (18.0 / scale).ceil() as usize
        };
        let mut bank = Vec::new();
        if radius != 0 {
            // Blackman-windowed sinc. Roll off before the lower Nyquist limit
            // and normalize each phase for unity DC gain.
            let cutoff = 0.9 * scale;
            for phase in 0..PHASES {
                let mut taps = Vec::with_capacity(radius * 2 + 1);
                for i in 0..=radius * 2 {
                    let x = i as f64 - radius as f64 - phase as f64 / PHASES as f64;
                    let a = PI * x / (radius + 1) as f64;
                    let window = 0.42 + 0.5 * a.cos() + 0.08 * (2.0 * a).cos();
                    let t = PI * cutoff * x;
                    taps.push((window * if t == 0.0 { 1.0 } else { t.sin() / t }) as f32);
                }
                let sum: f32 = taps.iter().sum();
                taps.iter_mut().for_each(|v| *v /= sum);
                bank.push(taps);
            }
        }
        Ok(Self {
            channels: channels as usize,
            rate,
            output_rate,
            radius,
            bank,
            samples: vec![0.0; radius],
            next: 0,
        })
    }

    pub fn push(&mut self, pcm: &[f32]) -> Result<Vec<f32>, String> {
        if pcm.len() % self.channels != 0 {
            return Err("Неполный кадр PCM".into());
        }
        let mono = pcm.chunks_exact(self.channels).map(|frame| {
            let v = frame.iter().sum::<f32>() / frame.len() as f32;
            if v.is_finite() {
                v.clamp(-1.0, 1.0)
            } else {
                0.0
            }
        });
        if self.radius == 0 {
            return Ok(mono.collect());
        }
        self.samples.extend(mono);
        Ok(self.convert())
    }

    pub fn finish(&mut self) -> Vec<f32> {
        // Supply exactly the missing right context, with no trailing delay.
        self.samples.resize(self.samples.len() + self.radius, 0.0);
        self.convert()
    }

    fn convert(&mut self) -> Vec<f32> {
        let mut output = Vec::new();
        let limit = self.samples.len().saturating_sub(2 * self.radius);
        // Keep the frame index separate so the phase never grows with the file.
        let mut frame = self.next / self.output_rate;
        let mut remainder = self.next % self.output_rate;
        while frame < limit {
            let phase = remainder * PHASES / self.output_rate;
            let filtered = self.samples[frame..]
                .iter()
                .zip(&self.bank[phase])
                .map(|(x, k)| x * k)
                .sum::<f32>();
            output.push(filtered.clamp(-1.0, 1.0));
            remainder += self.rate;
            frame += remainder / self.output_rate;
            remainder %= self.output_rate;
        }
        let consumed = frame.min(limit);
        self.samples.drain(..consumed);
        self.next = (frame - consumed) * self.output_rate + remainder;
        output
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn tone(rate: usize, hz: f64) -> Vec<f32> {
        (0..rate)
            .map(|i| (0.5 * (2.0 * PI * hz * i as f64 / rate as f64).sin()) as f32)
            .collect()
    }

    fn convert(src: &[f32], rate: usize, chunk: usize) -> Vec<f32> {
        let mut c = Converter::new(rate as i32, 1).unwrap();
        let mut out = Vec::new();
        for part in src.chunks(chunk) {
            out.extend(c.push(part).unwrap());
        }
        out.extend(c.finish());
        out
    }

    #[test]
    fn chunk_boundaries_do_not_change_time_or_audio() {
        for rate in [8_000, 16_000, 44_100, 48_000, 96_000] {
            let pcm = tone(rate, 997.0);
            let one = convert(&pcm, rate, rate);
            assert_eq!(one.len(), HZ);
            assert_eq!(one, convert(&pcm, rate, 137));
        }
    }

    #[test]
    fn no_aliasing_into_speech_band() {
        let rms = |hz| {
            let y = convert(&tone(44_100, hz), 44_100, 1024);
            let mid = &y[100..y.len() - 100];
            (mid.iter().map(|x| x * x).sum::<f32>() / mid.len() as f32).sqrt()
        };
        assert!((rms(1000.0) - 0.354).abs() < 0.005);
        assert!(rms(12_000.0) < 0.001);
    }

    #[test]
    fn short_buffers_and_stereo() {
        let mut c = Converter::new(16_000, 2).unwrap();
        assert_eq!(c.push(&[1.0, -1.0, 0.25, 0.75]).unwrap(), vec![0.0, 0.5]);
        assert!(c.push(&[0.0]).is_err());
        assert!(c.finish().is_empty());
        assert!(Converter::new(0, 1).is_err());
        assert!(Converter::new(48_000, 0).is_err());
        assert_eq!(convert(&[0.2; 3], 44_100, 1).len(), 2);
    }
}
