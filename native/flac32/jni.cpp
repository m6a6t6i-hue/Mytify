#include "reader.h"
#include <jni.h>
extern "C" JNIEXPORT jlong JNICALL Java_pl_mytify_mytify_NativeFlac32_nativeOpen(JNIEnv*,jobject,jint fd){
    try{return reinterpret_cast<jlong>(Flac32Reader::open(fd).release());}catch(...){return 0;}
}
extern "C" JNIEXPORT jlongArray JNICALL Java_pl_mytify_mytify_NativeFlac32_nativeInfo(JNIEnv* env,jobject,jlong handle){
    auto* p=reinterpret_cast<Flac32Reader*>(handle);
    if(!p)return nullptr;
    auto a=env->NewLongArray(2);
    if(a){jlong v[2]={static_cast<jlong>(p->rate()),static_cast<jlong>(p->frames())};env->SetLongArrayRegion(a,0,2,v);}
    return a;
}
extern "C" JNIEXPORT jint JNICALL Java_pl_mytify_mytify_NativeFlac32_nativeRead(JNIEnv* env,jobject,jlong handle,jobject buffer,jint offset,jint size){
    auto* p=reinterpret_cast<Flac32Reader*>(handle);
    auto* ptr=static_cast<uint8_t*>(env->GetDirectBufferAddress(buffer));
    const auto cap=env->GetDirectBufferCapacity(buffer);
    if(!p || !ptr || offset<0 || size<8 || size>65536 || int64_t(offset)+size>cap)return -1;
    try{return p->read(ptr+offset,size);}catch(...){return -1;}
}
extern "C" JNIEXPORT jboolean JNICALL Java_pl_mytify_mytify_NativeFlac32_nativeSeek(JNIEnv*,jobject,jlong handle,jlong frame){
    auto* p=reinterpret_cast<Flac32Reader*>(handle);
    try{return p && frame>=0 && p->seek(static_cast<uint64_t>(frame));}catch(...){return false;}
}
extern "C" JNIEXPORT void JNICALL Java_pl_mytify_mytify_NativeFlac32_nativeClose(JNIEnv*,jobject,jlong handle){
    delete reinterpret_cast<Flac32Reader*>(handle);
}
