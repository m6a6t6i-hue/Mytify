#include "reader.h"
#include <algorithm>
#include <cerrno>
#include <cstring>
#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>

std::unique_ptr<Flac32Reader> Flac32Reader::open(int fd) {
    const int owned=fcntl(fd,F_DUPFD_CLOEXEC,0);
    if(owned<0)return {};
    auto self=std::unique_ptr<Flac32Reader>(new Flac32Reader(owned));
    struct stat s{};
    uint8_t magic[4]{};
    if(fstat(owned,&s)!=0 || !S_ISREG(s.st_mode) || s.st_size<42 ||
       pread(owned,magic,4,0)!=4 || std::memcmp(magic,"fLaC",4)!=0)return {};
    self->size_=static_cast<uint64_t>(s.st_size);
    self->decoder_=FLAC__stream_decoder_new();
    if(!self->decoder_)return {};
    FLAC__stream_decoder_set_md5_checking(self->decoder_,true);
    if(FLAC__stream_decoder_init_stream(self->decoder_,input,seekInput,tell,length,eof,decoded,metadata,error,self.get())
        !=FLAC__STREAM_DECODER_INIT_STATUS_OK)return {};
    if(!FLAC__stream_decoder_process_until_end_of_metadata(self->decoder_) ||
       !self->valid_ || self->failed_)return {};
    return self;
}
Flac32Reader::~Flac32Reader(){
    if(decoder_){if(!finished_)FLAC__stream_decoder_finish(decoder_);FLAC__stream_decoder_delete(decoder_);}
    if(fd_>=0)close(fd_);
}
FLAC__StreamDecoderReadStatus Flac32Reader::input(const FLAC__StreamDecoder*,FLAC__byte* out,size_t* n,void* data){
    auto& s=*static_cast<Flac32Reader*>(data);
    if(!*n || s.failed_)return FLAC__STREAM_DECODER_READ_STATUS_ABORT;
    if(s.offset_>=s.size_){*n=0;return FLAC__STREAM_DECODER_READ_STATUS_END_OF_STREAM;}
    ssize_t got;
    do{got=pread(s.fd_,out,static_cast<size_t>(std::min<uint64_t>(*n,s.size_-s.offset_)),static_cast<off_t>(s.offset_));}while(got<0 && errno==EINTR);
    if(got<=0){s.failed_=true;*n=0;return FLAC__STREAM_DECODER_READ_STATUS_ABORT;}
    *n=static_cast<size_t>(got);s.offset_+=*n;
    return FLAC__STREAM_DECODER_READ_STATUS_CONTINUE;
}
FLAC__StreamDecoderSeekStatus Flac32Reader::seekInput(const FLAC__StreamDecoder*,FLAC__uint64 offset,void* data){
    auto& s=*static_cast<Flac32Reader*>(data);
    if(offset>s.size_)return FLAC__STREAM_DECODER_SEEK_STATUS_ERROR;
    s.offset_=offset;return FLAC__STREAM_DECODER_SEEK_STATUS_OK;
}
FLAC__StreamDecoderTellStatus Flac32Reader::tell(const FLAC__StreamDecoder*,FLAC__uint64* out,void* data){*out=static_cast<Flac32Reader*>(data)->offset_;return FLAC__STREAM_DECODER_TELL_STATUS_OK;}
FLAC__StreamDecoderLengthStatus Flac32Reader::length(const FLAC__StreamDecoder*,FLAC__uint64* out,void* data){*out=static_cast<Flac32Reader*>(data)->size_;return FLAC__STREAM_DECODER_LENGTH_STATUS_OK;}
FLAC__bool Flac32Reader::eof(const FLAC__StreamDecoder*,void* data){auto& s=*static_cast<Flac32Reader*>(data);return s.offset_>=s.size_;}
void Flac32Reader::metadata(const FLAC__StreamDecoder*,const FLAC__StreamMetadata* m,void* data){
    if(m->type!=FLAC__METADATA_TYPE_STREAMINFO)return;
    auto& s=*static_cast<Flac32Reader*>(data);
    const auto& i=m->data.stream_info;
    s.rate_=i.sample_rate;s.frames_=i.total_samples;
    s.valid_=i.channels==2 && i.bits_per_sample==32 && i.sample_rate>=8000 && i.sample_rate<=384000 &&
        i.total_samples>0 && i.total_samples<=uint64_t(i.sample_rate)*12*3600;
}
void Flac32Reader::error(const FLAC__StreamDecoder*,FLAC__StreamDecoderErrorStatus,void* data){static_cast<Flac32Reader*>(data)->failed_=true;}
FLAC__StreamDecoderWriteStatus Flac32Reader::decoded(const FLAC__StreamDecoder*,const FLAC__Frame* frame,const FLAC__int32*const samples[],void* data){
    auto& s=*static_cast<Flac32Reader*>(data);
    const auto& h=frame->header;
    if(s.failed_ || !s.valid_ || h.channels!=2 || h.bits_per_sample!=32 || h.sample_rate!=s.rate_ ||
       !h.blocksize || h.blocksize>65535 || s.cursor_!=s.block_.size()){
        s.failed_=true;return FLAC__STREAM_DECODER_WRITE_STATUS_ABORT;
    }
    try{s.block_.resize(size_t(h.blocksize)*8);}catch(...){s.failed_=true;return FLAC__STREAM_DECODER_WRITE_STATUS_ABORT;}
    s.cursor_=0;size_t p=0;
    for(unsigned i=0;i<h.blocksize;i++)for(unsigned c=0;c<2;c++){
        const uint32_t v=static_cast<uint32_t>(samples[c][i]);
        for(unsigned b=0;b<4;b++)s.block_[p++]=static_cast<uint8_t>(v>>(8*b));
    }
    return FLAC__STREAM_DECODER_WRITE_STATUS_CONTINUE;
}
bool Flac32Reader::finish(){
    if(finished_)return !failed_;
    // For complete streams, libFLAC checks the STREAMINFO MD5 on finish.
    // Seeking disables this whole-stream MD5 check; frame CRC checks remain.
    for(int i=0;i<64 && !failed_ && FLAC__stream_decoder_get_state(decoder_)!=FLAC__STREAM_DECODER_END_OF_STREAM;i++){
        if(!FLAC__stream_decoder_process_single(decoder_) || cursor_!=block_.size())failed_=true;
    }
    if(FLAC__stream_decoder_get_state(decoder_)!=FLAC__STREAM_DECODER_END_OF_STREAM)failed_=true;
    const bool ok=FLAC__stream_decoder_finish(decoder_);
    finished_=true;failed_=failed_ || !ok;
    return !failed_;
}
int Flac32Reader::read(uint8_t* out,size_t capacity){
    if(failed_ || !out || capacity<8 || capacity>65536)return -1;
    if(position_==frames_)return finish()?0:-1;
    size_t count=0;capacity=capacity/8*8;
    while(count<capacity && position_<frames_){
        for(int i=0;cursor_==block_.size() && i<64 && !failed_;i++){
            if(FLAC__stream_decoder_get_state(decoder_)==FLAC__STREAM_DECODER_END_OF_STREAM ||
               !FLAC__stream_decoder_process_single(decoder_)){failed_=true;break;}
        }
        if(failed_ || cursor_==block_.size()){failed_=true;return -1;}
        const size_t n=std::min(capacity-count,block_.size()-cursor_);
        if(n/8>frames_-position_){failed_=true;return -1;}
        std::memcpy(out+count,block_.data()+cursor_,n);
        cursor_+=n;count+=n;position_+=n/8;
    }
    if(position_==frames_ && (cursor_!=block_.size() || !finish())){failed_=true;return -1;}
    return static_cast<int>(count);
}
bool Flac32Reader::seek(uint64_t frame){
    if(failed_ || finished_ || frame>frames_)return false;
    if(frame==position_)return true;
    block_.clear();cursor_=0;
    if(frame==frames_){position_=frame;finished_=true;FLAC__stream_decoder_finish(decoder_);return true;}
    if(!FLAC__stream_decoder_seek_absolute(decoder_,frame) || failed_){failed_=true;return false;}
    position_=frame;return true;
}
