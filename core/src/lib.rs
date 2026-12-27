//! AUREL uses the native TinyASR file recognizer and a streaming audio converter.
//! Android owns audio capture, AAC decoding, scheduling and transcript persistence.

mod bridge;
mod pcm;

use pcm::Converter;
use self_cell::self_cell;
use serde_json::json;
use tinyasr::{Models, Transcription, DEFAULT_BEAM};

// Transcription borrows its model. Keep the two together, with the recognizer
// always dropped first, without leaking a model or forging a 'static lifetime.
self_cell!(
    struct Recognizer {
        owner: Models,
        #[not_covariant]
        dependent: Transcription,
    }
);

struct Engine {
    pcm: Converter,
    asr: Recognizer,
    finished: bool,
}

impl Engine {
    fn new(
        model: &str,
        vad: &str,
        context: &str,
        rate: i32,
        channels: i32,
    ) -> Result<Self, String> {
        let pcm = Converter::new(rate, channels)?;
        let models = Models::load_file(model, vad)
            .map_err(|why| format!("Не удалось открыть модели TinyASR: {why}"))?;
        let asr = Recognizer::try_new(models, |m| {
            let mut file = Transcription::new(m, "ru", DEFAULT_BEAM)?;
            if !context.trim().is_empty() {
                file.set_context(&[(context, 2.0)], 0.0);
            }
            Ok::<_, String>(file)
        })?;
        Ok(Self {
            pcm,
            asr,
            finished: false,
        })
    }

    /// Some(input) feeds a chunk; None flushes the filter and closes the stream.
    /// Drain all available words after each step, including the final tail.
    fn process(&mut self, input: Option<&[f32]>) -> Result<String, String> {
        if self.finished {
            return Err("Распознавание уже завершено".into());
        }
        let audio = match input {
            Some(data) => self.pcm.push(data)?,
            None => self.pcm.finish(),
        };
        let mut words = Vec::new();
        self.asr.with_dependent_mut(|_, file| {
            file.push(&audio);
            if input.is_none() {
                file.finish();
            }
            for w in file.by_ref().flatten() {
                words.push(json!({
                    "text": w.text,
                    "start": w.start,
                    "end": w.end,
                    "join": w.join,
                }));
            }
        });
        self.finished = input.is_none();
        serde_json::to_string(&words).map_err(|e| e.to_string())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn missing_model_is_an_error() {
        assert!(Engine::new("", "", "", 44_100, 1).is_err());
    }

    #[test]
    fn model_smoke_test_when_available() {
        let model = std::env::var("AUREL_ASR");
        let vad = std::env::var("AUREL_VAD");
        if model.is_err() && vad.is_err() {
            return;
        }
        let mut engine =
            Engine::new(&model.unwrap(), &vad.unwrap(), "Совещание", 44_100, 1).unwrap();
        let second = vec![0.0; 44_100];
        for _ in 0..5 {
            assert_eq!(engine.process(Some(&second)).unwrap(), "[]");
        }
        assert_eq!(engine.process(None).unwrap(), "[]");
        assert!(engine.process(None).is_err());
        assert!(engine.process(Some(&second)).is_err());
    }
}
