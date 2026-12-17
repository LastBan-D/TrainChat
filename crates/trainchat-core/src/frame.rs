//! Кадрирование потока: `[2 байта длины BE][payload]`.
//!
//! Один кадр — одно сообщение протокола или часть вложения. Лимит 65535
//! байт сохранён, чтобы кадр гарантированно влезал в один шифрованный блок.

use crate::error::{Error, Result};
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};

pub const MAX_PAYLOAD_SIZE: usize = 0xFFFF;

/// Упаковывает payload в кадр. Буфер выделяется один раз и сразу с заголовком,
/// без промежуточной копии.
pub fn encode_frame(payload: &[u8]) -> Result<Vec<u8>> {
    if payload.len() > MAX_PAYLOAD_SIZE {
        return Err(Error::FrameTooLarge(payload.len(), MAX_PAYLOAD_SIZE));
    }
    let mut framed = Vec::with_capacity(payload.len() + 2);
    framed.extend_from_slice(&(payload.len() as u16).to_be_bytes());
    framed.extend_from_slice(payload);
    Ok(framed)
}

/// Разбирает готовый кадр. Длина должна совпадать с фактической.
pub fn decode_frame(framed: &[u8]) -> Result<&[u8]> {
    if framed.len() < 2 {
        return Err(Error::MalformedFrame(format!(
            "frame is too short: {}",
            framed.len()
        )));
    }
    let declared = u16::from_be_bytes([framed[0], framed[1]]) as usize;
    let actual = framed.len() - 2;
    if declared != actual {
        return Err(Error::MalformedFrame(format!(
            "length mismatch: declared={declared}, actual={actual}"
        )));
    }
    Ok(&framed[2..])
}

/// Читает один кадр из асинхронного потока.
/// `Ok(None)` — поток штатно закрыт на границе кадра.
pub async fn read_frame<R: AsyncRead + Unpin>(reader: &mut R) -> Result<Option<Vec<u8>>> {
    let mut header = [0u8; 2];
    match reader.read_exact(&mut header).await {
        Ok(_) => {}
        Err(error) if error.kind() == std::io::ErrorKind::UnexpectedEof => return Ok(None),
        Err(error) => return Err(Error::Io(error)),
    }
    let length = u16::from_be_bytes(header) as usize;
    let mut payload = vec![0u8; length];
    reader.read_exact(&mut payload).await?;
    Ok(Some(payload))
}

/// Пишет один кадр в асинхронный поток и сбрасывает буфер.
pub async fn write_frame<W: AsyncWrite + Unpin>(writer: &mut W, payload: &[u8]) -> Result<()> {
    let framed = encode_frame(payload)?;
    writer.write_all(&framed).await?;
    writer.flush().await?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn roundtrip_and_limits() {
        let framed = encode_frame(b"hello").unwrap();
        assert_eq!(&framed, b"\x00\x05hello");
        assert_eq!(decode_frame(&framed).unwrap(), b"hello");

        assert!(encode_frame(&vec![0u8; MAX_PAYLOAD_SIZE + 1]).is_err());
        assert!(encode_frame(&vec![0u8; MAX_PAYLOAD_SIZE]).is_ok());

        assert!(decode_frame(b"\x00").is_err());
        assert!(decode_frame(b"\x00\x05hell").is_err());
        assert!(decode_frame(b"\x00\x05hello").is_ok());
    }

    #[tokio::test]
    async fn async_stream_multiple_frames() {
        let (mut client, mut server) = tokio::io::duplex(1024);
        let writer = tokio::spawn(async move {
            write_frame(&mut client, b"first").await.unwrap();
            write_frame(&mut client, b"second").await.unwrap();
            client.shutdown().await.unwrap();
        });
        assert_eq!(read_frame(&mut server).await.unwrap().unwrap(), b"first");
        assert_eq!(read_frame(&mut server).await.unwrap().unwrap(), b"second");
        assert!(read_frame(&mut server).await.unwrap().is_none());
        writer.await.unwrap();
    }

    #[tokio::test]
    async fn empty_frame_is_valid() {
        let (mut client, mut server) = tokio::io::duplex(64);
        write_frame(&mut client, b"").await.unwrap();
        let payload = read_frame(&mut server).await.unwrap().unwrap();
        assert!(payload.is_empty());
    }
}
