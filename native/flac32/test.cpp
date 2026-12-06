#include "reader.h"
#include <FLAC/stream_encoder.h>
#include <array>
#include <cstdio>
#include <cstdlib>
#include <fcntl.h>
#include <limits>
#include <unistd.h>
#include <vector>
#define CHECK(x) do { if(!(x)){std::fprintf(stderr,"Failed: %s (%d)\n",#x,__LINE__);return 1;} } while(0)
int main(){
    char path[]="/tmp/mytify-flac32-XXXXXX";
    int fd=mkstemp(path);CHECK(fd>=0);close(fd);
    struct Cleanup{const char* path;~Cleanup(){unlink(path);}} cleanup{path};
    constexpr unsigned frames=10009;
    std::vector<FLAC__int32> pcm(frames*2);
    const std::array<int32_t,8> special={INT32_MIN,INT32_MAX,-1,1,0x12345679,-123456789,0,0x40000001};
    for(size_t i=0;i<pcm.size();i++)pcm[i]=special[i%special.size()];
    auto* enc=FLAC__stream_encoder_new();CHECK(enc);
    CHECK(FLAC__stream_encoder_set_channels(enc,2));
    CHECK(FLAC__stream_encoder_set_bits_per_sample(enc,32));
    CHECK(FLAC__stream_encoder_set_sample_rate(enc,96000));
    CHECK(FLAC__stream_encoder_set_compression_level(enc,5));
    CHECK(FLAC__stream_encoder_set_total_samples_estimate(enc,frames));
    CHECK(FLAC__stream_encoder_init_file(enc,path,nullptr,nullptr)==FLAC__STREAM_ENCODER_INIT_STATUS_OK);
    CHECK(FLAC__stream_encoder_process_interleaved(enc,pcm.data(),frames));
    CHECK(FLAC__stream_encoder_finish(enc));FLAC__stream_encoder_delete(enc);
    auto open=[&](){int f=::open(path,O_RDONLY);auto result=Flac32Reader::open(f);close(f);return result;};
    auto verify=[&](Flac32Reader& reader,size_t start){
        std::array<uint8_t,1032> b{};size_t at=start*2;
        for(;;){
            const int n=reader.read(b.data(),b.size());
            if(n<0)return false;if(!n)break;
            for(int j=0;j<n;j+=4){
                uint32_t v=0;for(int k=0;k<4;k++)v|=uint32_t(b[j+k])<<(8*k);
                if(at>=pcm.size() || v!=static_cast<uint32_t>(pcm[at++]))return false;
            }
        }
        return at==pcm.size();
    };
    auto full=open();CHECK(full && full->rate()==96000 && full->frames()==frames);
    CHECK(verify(*full,0));
    auto seeked=open();CHECK(seeked && seeked->seek(4444));CHECK(verify(*seeked,4444));
    // Truncation must fail instead of padding the missing samples with silence.
    fd=::open(path,O_RDWR);CHECK(fd>=0);auto end=lseek(fd,0,SEEK_END);CHECK(end>128);
    CHECK(ftruncate(fd,end-32)==0);close(fd);
    auto truncated=open();
    if(truncated){CHECK(!verify(*truncated,0));}
    return 0;
}
