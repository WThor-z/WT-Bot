use super::*;
use aws_lc_rs::digest::{SHA256, digest};
use base64::{Engine, engine::general_purpose::STANDARD};
use jpeg_decoder::{CodingProcess, Decoder, PixelFormat};

const MAX_BYTES: usize = 64 * 1024;
const EDGE: u16 = 256;

/// Validate outside the DB queue. This type cannot contain an unbounded
/// original, a filename or a URL supplied by the editing device.
pub struct AvatarImage {
    pub(super) id: String,
    pub(super) jpeg: Vec<u8>,
}

impl AvatarImage {
    pub fn decode(encoded: &str) -> Result<Self> {
        ensure!(encoded.len() <= MAX_BYTES.div_ceil(3) * 4, "too_large");
        let jpeg = STANDARD.decode(encoded).context("invalid_request")?;
        ensure!(jpeg.len() <= MAX_BYTES, "too_large");
        ensure!(jpeg.ends_with(&[0xff, 0xd9]), "invalid_request");
        let mut decoder = Decoder::new(jpeg.as_slice());
        decoder.set_max_decoding_buffer_size(usize::from(EDGE).pow(2) * 3);
        decoder.read_info().context("invalid_request")?;
        let info = decoder.info().context("invalid_request")?;
        ensure!(
            info.width == EDGE
                && info.height == EDGE
                && info.pixel_format == PixelFormat::RGB24
                && info.coding_process == CodingProcess::DctSequential,
            "invalid_request"
        );
        decoder.decode().context("invalid_request")?;
        let id = digest(&SHA256, &jpeg).as_ref().iter().fold(
            String::with_capacity(64),
            |mut id, byte| {
                use std::fmt::Write;
                write!(id, "{byte:02x}").unwrap();
                id
            },
        );
        Ok(Self { id, jpeg })
    }
}

impl Store {
    pub fn bot_avatar(&self, bot: &str, id: &str) -> Result<String> {
        check_text(bot, "bot ID", 256).context("invalid_request")?;
        ensure!(id.len() == 64, "invalid_request");
        let jpeg: Vec<u8> = self
            .conn
            .query_row(
                "SELECT a.jpeg FROM bot_avatars a JOIN bot_versions v ON a.bot_id=v.bot_id
             WHERE a.bot_id=?1 AND v.avatar_id=?2 AND
                   v.version=(SELECT MAX(version) FROM bot_versions WHERE bot_id=?1)",
                params![bot, id],
                |row| row.get(0),
            )
            .optional()?
            .context("version_conflict")?;
        Ok(STANDARD.encode(jpeg))
    }
}
