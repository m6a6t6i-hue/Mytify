#pragma once
#include <FLAC/stream_decoder.h>
#include <cstddef>
#include <cstdint>
#include <memory>
#include <vector>

// Seekable native FLAC, stereo, 32 valid bits. Owned duplicate of a whole-file fd.
// The decoded bytes are signed little-endian PCM32, with no floating-point step.
class Flac32Reader {
public:
    static std::unique_ptr<Flac32Reader> open(int fd);
    ~Flac32Reader();
    Flac32Reader(const Flac32Reader&) = delete;
    Flac32Reader& operator=(const Flac32Reader&) = delete;
    unsigned rate() const { return rate_; }
    uint64_t frames() const { return frames_; }
    // Returns a whole number of frames, 0 at verified end, -1 on decode error.
    int read(uint8_t* out, size_t capacity);
    bool seek(uint64_t frame);
private:
    explicit Flac32Reader(int fd):fd_(fd){}
    static FLAC__StreamDecoderReadStatus input(const FLAC__StreamDecoder*,FLAC__byte[],size_t*,void*);
    static FLAC__StreamDecoderSeekStatus seekInput(const FLAC__StreamDecoder*,FLAC__uint64,void*);
    static FLAC__StreamDecoderTellStatus tell(const FLAC__StreamDecoder*,FLAC__uint64*,void*);
    static FLAC__StreamDecoderLengthStatus length(const FLAC__StreamDecoder*,FLAC__uint64*,void*);
    static FLAC__bool eof(const FLAC__StreamDecoder*,void*);
    static FLAC__StreamDecoderWriteStatus decoded(const FLAC__StreamDecoder*,const FLAC__Frame*,const FLAC__int32*const[],void*);
    static void metadata(const FLAC__StreamDecoder*,const FLAC__StreamMetadata*,void*);
    static void error(const FLAC__StreamDecoder*,FLAC__StreamDecoderErrorStatus,void*);
    bool finish();
    int fd_=-1;
    FLAC__StreamDecoder* decoder_=nullptr;
    uint64_t size_=0, offset_=0, frames_=0, position_=0;
    unsigned rate_=0;
    bool valid_=false, failed_=false, finished_=false;
    std::vector<uint8_t> block_;
    size_t cursor_=0;
};
