//! RNNoise for the recognition stream only. The archived recording stays intact.
use crate::pcm::Converter;
use nnnoiseless::DenoiseState;

pub const RATE: usize = 48_000;
const FRAME: usize = DenoiseState::FRAME_SIZE;

pub struct Denoiser {
    network: Box<DenoiseState<'static>>,
    pending: Vec<f32>,
    previous: Vec<f32>,
    to_asr: Converter,
}

impl Denoiser {
    pub fn new() -> Result<Self, String> {
        Ok(Self {
            network: DenoiseState::new(),
            pending: Vec::new(),
            previous: Vec::with_capacity(FRAME),
            to_asr: Converter::new(RATE as i32, 1)?,
        })
    }

    pub fn process(&mut self, mono: &[f32], eof: bool) -> Result<Vec<f32>, String> {
        self.pending.extend_from_slice(mono);
        let remaining = self.previous.len() + self.pending.len();
        if eof {
            // Pad a partial frame and flush the network's one-frame lookahead.
            self.pending
                .resize(self.pending.len().next_multiple_of(FRAME) + FRAME, 0.0);
        }

        let mut clean = Vec::with_capacity(remaining);
        let mut input = [0.0; FRAME];
        let mut output = [0.0; FRAME];
        for frame in self.pending.chunks_exact(FRAME) {
            // nnnoiseless expects floating point samples on the signed PCM16 scale.
            for (dst, sample) in input.iter_mut().zip(frame) {
                *dst = (sample * 32768.0).min(32767.0);
            }
            self.network.process_frame(&mut output, &input);
            // The first output has no matching input. Keep some original signal
            // in subsequent frames so that quiet speech is never hard-gated.
            clean.extend(
                self.previous.iter().zip(&output)
                    .map(|(dry, wet)| 0.2 * dry + 0.8 * (wet / 32768.0)),
            );
            self.previous.clear();
            self.previous.extend_from_slice(frame);
        }
        self.pending.drain(..self.pending.len() / FRAME * FRAME);
        clean.truncate(remaining);
        let mut result = self.to_asr.push(&clean)?;
        if eof {
            result.extend(self.to_asr.finish());
        }
        Ok(result)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn clean(samples: &[f32], chunk: usize) -> Vec<f32> {
        let mut d = Denoiser::new().unwrap();
        let mut output = Vec::new();
        for block in samples.chunks(chunk) {
            output.extend(d.process(block, false).unwrap());
        }
        output.extend(d.process(&[], true).unwrap());
        output
    }

    #[test]
    fn preserves_timing_including_a_partial_last_frame() {
        for len in [0, 1, FRAME - 1, FRAME, FRAME + 1, 5 * FRAME + 37] {
            let mut input = vec![0.0; len];
            if len > 0 {
                input[(len - 1) / 3 * 3] = 0.5;
            }
            let output = clean(&input, 73);
            assert_eq!(output.len(), len.div_ceil(3));
            assert_eq!(output, clean(&input, 4096));
            if len > 0 {
                assert!(output.last().unwrap().abs() > 0.01);
            }
        }
    }

    #[test]
    fn attenuates_stationary_noise_without_cutting_time() {
        let mut seed = 123_u32;
        let noise: Vec<_> = (0..RATE).map(|_| {
            seed = seed.wrapping_mul(1664525).wrapping_add(1013904223);
            (seed as f32 / u32::MAX as f32 - 0.5) * 0.1
        }).collect();
        let mut plain = Converter::new(RATE as i32, 1).unwrap();
        let mut unfiltered = plain.push(&noise).unwrap();
        unfiltered.extend(plain.finish());
        let filtered = clean(&noise, 997);
        assert_eq!(filtered.len(), unfiltered.len());
        let energy = |x: &[f32]| x[x.len() / 2..].iter().map(|s| s * s).sum::<f32>();
        assert!(energy(&filtered) < energy(&unfiltered) * 0.5);
    }
}
