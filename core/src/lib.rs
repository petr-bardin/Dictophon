//! AUREL uses the native TinyASR file recognizer and a streaming audio converter.
//! Android owns audio capture, AAC decoding, scheduling and transcript persistence.

mod bridge;
mod denoise;
mod pcm;

use pcm::Converter;
use self_cell::self_cell;
use serde_json::{json, Value};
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

/// Settings belong to one job. The same model weights serve all three profiles.
struct Settings {
    beam: usize,
    bonus: f32,
    retry: bool,
    denoise: bool,
    terms: Vec<String>,
    title: String,
}

impl Settings {
    fn parse(raw: &str) -> Result<Self, String> {
        let cfg: Value =
            serde_json::from_str(raw).map_err(|_| "Неверные параметры распознавания")?;
        let (beam, bonus) = match cfg["profile"].as_str() {
            Some("MEETING") => (DEFAULT_BEAM, 0.55),
            Some("DICTATION") => (DEFAULT_BEAM, 0.20),
            Some("LECTURE") => (6, 0.40),
            _ => return Err("Неизвестный профиль".into()),
        };
        let retry = cfg["retry"].as_bool().ok_or("Неверный режим повтора")?;
        let mut terms = Vec::new();
        for value in cfg["terms"].as_array().ok_or("Неверный словарь")? {
            let term = value.as_str().ok_or("Неверный термин")?.trim();
            if term.is_empty() {
                continue;
            }
            if terms.len() >= 120 || term.chars().count() > 64 {
                return Err("Превышен размер словаря".into());
            }
            terms.push(term.to_owned());
        }
        let title = cfg["title"].as_str().unwrap_or("").trim().to_string();
        Ok(Self {
            beam,
            bonus,
            retry,
            denoise: cfg["denoise"].as_bool().unwrap_or(false),
            terms,
            title,
        })
    }
}

struct Engine {
    pcm: Converter,
    denoiser: Option<denoise::Denoiser>,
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
        let cfg = Settings::parse(context)?;
        let (pcm, denoiser) = if cfg.denoise {
            (
                Converter::to_rate(rate, channels, denoise::RATE)?,
                Some(denoise::Denoiser::new()?),
            )
        } else {
            (Converter::new(rate, channels)?, None)
        };
        let mut models = Models::load_file(model, vad)
            .map_err(|why| format!("Не удалось открыть модели TinyASR: {why}"))?;
        // Bound the worker pool even on big.LITTLE devices. The decoder runs off the UI thread.
        let cpus = std::thread::available_parallelism().map_or(1, usize::from);
        models.set_threads(cpus.min(4));
        let asr = Recognizer::try_new(models, |m| {
            let mut file = Transcription::new(m, "ru", cfg.beam)?;
            file.set_file_decoding(cfg.bonus, cfg.retry);
            if !cfg.terms.is_empty() {
                let phrases: Vec<_> = cfg.terms.iter().map(String::as_str).collect();
                file.set_context_phrases(&phrases, 1.3);
            } else if !cfg.title.is_empty() {
                file.set_context(&[(&cfg.title, 2.0)], 0.0);
            }
            Ok::<_, String>(file)
        })?;
        Ok(Self {
            pcm,
            denoiser,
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
        let mut audio = match input {
            Some(data) => self.pcm.push(data)?,
            None => self.pcm.finish(),
        };
        if let Some(denoiser) = &mut self.denoiser {
            audio = denoiser.process(&audio, input.is_none())?;
        }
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
            #[cfg(not(target_os = "android"))]
            if input.is_none() {
                let (retried, replaced) = file.retry_stats();
                eprintln!("AUREL retry stats: retried={retried} replaced={replaced}");
            }
        });
        self.finished = input.is_none();
        serde_json::to_string(&words).map_err(|e| e.to_string())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const TEST_CFG: &str = r#"{"profile":"MEETING","terms":["ГИП","API"],"retry":true}"#;

    #[test]
    fn settings_are_session_local() {
        let meeting = Settings::parse(TEST_CFG).unwrap();
        let lecture = Settings::parse(r#"{"profile":"LECTURE","terms":[],"retry":false}"#).unwrap();
        let close = Settings::parse(r#"{"profile":"DICTATION","terms":[],"retry":true}"#).unwrap();
        assert_eq!(meeting.terms, ["ГИП", "API"]);
        assert_eq!(meeting.bonus, 0.55);
        assert!(!meeting.denoise);
        assert!(meeting.retry && !lecture.retry);
        assert!(
            lecture.beam > meeting.beam
                && meeting.bonus > lecture.bonus
                && lecture.bonus > close.bonus
        );
        assert!(Settings::parse("{}").is_err());
        assert!(Settings::parse(&TEST_CFG.replace("MEETING", "unknown")).is_err());
        assert!(Settings::parse(&TEST_CFG.replace("ГИП", &"а".repeat(65))).is_err());
    }

    #[test]
    fn missing_model_is_an_error() {
        assert!(Engine::new("", "", TEST_CFG, 44_100, 1).is_err());
    }

    #[test]
    fn model_smoke_test_when_available() {
        let model = std::env::var("AUREL_ASR");
        let vad = std::env::var("AUREL_VAD");
        if model.is_err() && vad.is_err() {
            return;
        }
        let (model, vad) = (model.unwrap(), vad.unwrap());
        for denoise in [false, true] {
            let mut cfg: Value = serde_json::from_str(TEST_CFG).unwrap();
            cfg["denoise"] = json!(denoise);
            let mut engine = Engine::new(&model, &vad, &cfg.to_string(), 44_100, 1).unwrap();
            assert_eq!(engine.denoiser.is_some(), denoise);
            let second = vec![0.0; 44_100];
            for _ in 0..5 {
                assert_eq!(engine.process(Some(&second)).unwrap(), "[]");
            }
            assert_eq!(engine.process(None).unwrap(), "[]");
            assert!(engine.process(None).is_err());
            assert!(engine.process(Some(&second)).is_err());
        }
    }
}
