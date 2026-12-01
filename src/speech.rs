// Self-hosted speech: each stage is one subprocess, so any of them can be swapped on its own.
// Binaries and models come from scripts/setup-speech.sh, under $WATCHMAN_MODELS (default ./models).
use std::path::{Path, PathBuf};
use std::process::Stdio;
use tokio::io::AsyncWriteExt;
use tokio::process::Command;

const MAX_SECONDS: &str = "30"; // matches the watch's recording cap

fn models() -> PathBuf {
    std::env::var_os("WATCHMAN_MODELS").filter(|v| !v.is_empty()).map(Into::into).unwrap_or_else(|| "models".into())
}

/// The Piper model for a voice name (validated by config: a plain file name).
pub fn voice_file(voice: &str) -> PathBuf {
    models().join(format!("{voice}.onnx"))
}

// Runs cmd (feeding stdin if given) and returns stdout, or an error naming the tool and its stderr.
async fn run(cmd: Command, stdin: Option<&str>) -> Result<String, String> {
    let name = cmd.as_std().get_program().to_string_lossy().into_owned();
    let out = output(cmd, stdin).await?;
    if !out.status.success() {
        let err = String::from_utf8_lossy(&out.stderr);
        return Err(format!("{name} {}: {}", out.status, err.trim()));
    }
    Ok(String::from_utf8_lossy(&out.stdout).into_owned())
}

// Runs cmd (feeding stdin if given) to the end, whatever its exit status.
pub(crate) async fn output(mut cmd: Command, stdin: Option<&str>) -> Result<std::process::Output, String> {
    let name = cmd.as_std().get_program().to_string_lossy().into_owned();
    cmd.stdin(if stdin.is_some() { Stdio::piped() } else { Stdio::null() })
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .kill_on_drop(true); // a dropped request (client gone) doesn't leave the tool running
    let mut child = cmd.spawn().map_err(|e| format!("{name}: {e}"))?;
    if let Some(text) = stdin {
        let mut pipe = child.stdin.take().expect("stdin piped");
        pipe.write_all(text.as_bytes()).await.map_err(|e| format!("{name} stdin: {e}"))?;
    } // pipe dropped here: EOF
    child.wait_with_output().await.map_err(|e| format!("{name}: {e}"))
}

/// Any clip ffmpeg can read → 16 kHz mono 16-bit WAV (what whisper.cpp wants), cut at 30 s.
pub async fn to_wav(clip: &Path, wav: &Path) -> Result<(), String> {
    let mut cmd = Command::new("ffmpeg");
    cmd.args(["-nostdin", "-loglevel", "error", "-y", "-i"]).arg(clip)
        .args(["-t", MAX_SECONDS, "-ar", "16000", "-ac", "1", "-c:a", "pcm_s16le"]).arg(wav);
    run(cmd, None).await.map(drop)
}

/// whisper.cpp: WAV → transcript ("" when nothing was said, or only whisper's silence fillers).
pub async fn transcribe(wav: &Path) -> Result<String, String> {
    let m = models();
    let mut cmd = Command::new(m.join("whisper.cpp/build/bin/whisper-cli"));
    cmd.arg("-m").arg(m.join("ggml-base.en.bin")).args(["-l", "en", "-nt", "-np", "-f"]).arg(wav);
    Ok(clean_transcript(&run(cmd, None).await?))
}

/// Piper: text → WAV file (22.05 kHz mono), which the watch's MediaPlayer plays.
pub async fn synthesize(text: &str, voice: &str, wav: &Path) -> Result<(), String> {
    let m = models();
    let mut cmd = Command::new(m.join("piper/piper"));
    cmd.arg("--model").arg(voice_file(voice)).arg("--output_file").arg(wav);
    // Piper reads one utterance per line; the answer is spoken as one.
    run(cmd, Some(&format!("{}\n", text.replace(['\r', '\n'], " ")))).await.map(drop)
}

/// WAV → Ogg Opus, mono 24 kbps (about a tenth of Piper's WAV). Android's MediaPlayer plays it.
pub async fn to_ogg(wav: &Path, ogg: &Path) -> Result<(), String> {
    let mut cmd = Command::new("ffmpeg");
    cmd.args(["-nostdin", "-loglevel", "error", "-y", "-i"]).arg(wav)
        .args(["-ac", "1", "-c:a", "libopus", "-b:a", "24k", "-application", "voip", "-f", "ogg"]).arg(ogg);
    run(cmd, None).await.map(drop)
}

// Joins whisper's lines, drops non-speech markers like "[BLANK_AUDIO]" or "(wind blowing)" and silence fillers.
fn clean_transcript(raw: &str) -> String {
    let mut depth = 0u32;
    let kept: String = raw
        .chars()
        .filter(|&c| match c {
            '[' | '(' => { depth += 1; false }
            ']' | ')' => { depth = depth.saturating_sub(1); false }
            _ => depth == 0,
        })
        .collect();
    let text = kept.split_whitespace().collect::<Vec<_>>().join(" ");
    let bare = text.trim_matches(|c: char| !c.is_alphanumeric()).to_lowercase();
    // What whisper hears in silence or a breath; nobody asks a watch just this.
    if ["", "you", "thank you", "thanks for watching"].contains(&bare.as_str()) { String::new() } else { text }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn transcript_cleanup() {
        assert_eq!(clean_transcript(" Hello there.\n How are you?\n"), "Hello there. How are you?");
        assert_eq!(clean_transcript(" [BLANK_AUDIO]\n"), "");
        assert_eq!(clean_transcript("(wind blowing) What time is it? [music]"), "What time is it?");
        assert_eq!(clean_transcript(" you\n"), "");
        assert_eq!(clean_transcript(" Thank you.\n"), "");
        assert_eq!(clean_transcript(" ...\n"), "");
        assert_eq!(clean_transcript(" You there?\n"), "You there?");
    }

    #[tokio::test]
    #[ignore = "needs models/ from scripts/setup-speech.sh; run with cargo test -- --ignored"]
    async fn speech_round_trip() {
        let dir = std::env::temp_dir().join(format!("watchman-speech-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let (spoken, wav) = (dir.join("spoken.wav"), dir.join("16k.wav"));
        synthesize("The weather is sunny today.", "en_US-lessac-medium", &spoken).await.unwrap();
        to_wav(&spoken, &wav).await.unwrap();
        let heard = transcribe(&wav).await.unwrap();
        std::fs::remove_dir_all(&dir).unwrap();
        assert!(heard.to_lowercase().contains("sunny"), "heard {heard:?}");
    }
}
