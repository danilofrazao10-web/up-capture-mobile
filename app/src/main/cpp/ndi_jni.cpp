// UP Capture Mobile - ponte JNI entre o Kotlin e a libndi.so oficial
// (baixada pelo usuário em ndi.video, SDK "NDI 6 SDK (Android)").
//
// As structs abaixo espelham o layout oficial da NDI (o mesmo already
// usado no UP Capture pra Windows, só que aqui a gente linka direto
// contra a libndi.so em vez de carregar por LoadLibrary/dlopen).

#include <jni.h>
#include <cstdint>
#include <cstring>
#include <android/log.h>

#define LOG_TAG "UPCaptureMobileNdi"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

extern "C" {

typedef void* NDIlib_send_instance_t;

struct NDIlib_send_create_t {
    const char* p_ndi_name;
    const char* p_groups;
    bool clock_video;
    bool clock_audio;
};

// FourCC 'RGBA' - o buffer que o Android entrega (ImageReader, formato
// RGBA_8888) já está nessa ordem de bytes, então não precisa converter
// canal nenhum antes de mandar pra NDI.
static const int NDI_FOURCC_RGBA = 'R' | ('G' << 8) | ('B' << 16) | ((int)'A' << 24);

struct NDIlib_video_frame_v2_t {
    int xres, yres;
    int FourCC;
    int frame_rate_N, frame_rate_D;
    float picture_aspect_ratio;
    int frame_format_type;
    int64_t timecode;
    uint8_t* p_data;
    int line_stride_in_bytes;
    const char* p_metadata;
    int64_t timestamp;
};

struct NDIlib_audio_frame_v2_t {
    int sample_rate;
    int no_channels;
    int no_samples;
    int64_t timecode;
    float* p_data;
    int channel_stride_in_bytes;
    const char* p_metadata;
    int64_t timestamp;
};

bool NDIlib_initialize();
NDIlib_send_instance_t NDIlib_send_create(const NDIlib_send_create_t*);
void NDIlib_send_destroy(NDIlib_send_instance_t);
void NDIlib_send_send_video_v2(NDIlib_send_instance_t, const NDIlib_video_frame_v2_t*);
void NDIlib_send_send_audio_v2(NDIlib_send_instance_t, const NDIlib_audio_frame_v2_t*);

} // extern "C"

static bool g_ndiPronta = false;

extern "C" JNIEXPORT jboolean JNICALL
Java_com_upfire_upcapturemobile_NdiBridge_nativeInicializar(JNIEnv*, jobject) {
    if (!g_ndiPronta) {
        g_ndiPronta = NDIlib_initialize();
        if (!g_ndiPronta) LOGE("NDIlib_initialize falhou (aparelho não suportado?)");
    }
    return g_ndiPronta;
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_upfire_upcapturemobile_NdiBridge_nativeCriarEnvio(JNIEnv* env, jobject, jstring nome) {
    if (!g_ndiPronta) return 0;
    const char* nomeC = env->GetStringUTFChars(nome, nullptr);

    NDIlib_send_create_t config = {};
    config.p_ndi_name = nomeC;
    config.clock_video = false;
    config.clock_audio = false;

    NDIlib_send_instance_t envio = NDIlib_send_create(&config);
    env->ReleaseStringUTFChars(nome, nomeC);

    if (!envio) LOGE("NDIlib_send_create retornou nulo");
    return (jlong)(intptr_t)envio;
}

extern "C" JNIEXPORT void JNICALL
Java_com_upfire_upcapturemobile_NdiBridge_nativeMandarQuadro(
    JNIEnv* env, jobject, jlong alca, jobject bufferDireto,
    jint largura, jint altura, jint passoLinha) {
    if (alca == 0) return;
    auto envio = (NDIlib_send_instance_t)(intptr_t)alca;

    uint8_t* dados = (uint8_t*)env->GetDirectBufferAddress(bufferDireto);
    if (!dados) return;

    NDIlib_video_frame_v2_t quadro = {};
    quadro.xres = largura;
    quadro.yres = altura;
    quadro.FourCC = NDI_FOURCC_RGBA;
    quadro.frame_rate_N = 30;
    quadro.frame_rate_D = 1;
    quadro.picture_aspect_ratio = (float)largura / (float)altura;
    quadro.frame_format_type = 1; // progressivo
    quadro.p_data = dados;
    quadro.line_stride_in_bytes = passoLinha;

    NDIlib_send_send_video_v2(envio, &quadro);
}

extern "C" JNIEXPORT void JNICALL
Java_com_upfire_upcapturemobile_NdiBridge_nativeMandarAudio(
    JNIEnv* env, jobject, jlong alca, jfloatArray amostras,
    jint taxaAmostragem, jint numAmostras) {
    if (alca == 0) return;
    auto envio = (NDIlib_send_instance_t)(intptr_t)alca;

    jfloat* dados = env->GetFloatArrayElements(amostras, nullptr);
    if (!dados) return;

    NDIlib_audio_frame_v2_t quadro = {};
    quadro.sample_rate = taxaAmostragem;
    quadro.no_channels = 1;
    quadro.no_samples = numAmostras;
    quadro.p_data = dados;
    quadro.channel_stride_in_bytes = numAmostras * (int)sizeof(float);

    NDIlib_send_send_audio_v2(envio, &quadro);

    env->ReleaseFloatArrayElements(amostras, dados, JNI_ABORT);
}

extern "C" JNIEXPORT void JNICALL
Java_com_upfire_upcapturemobile_NdiBridge_nativeDestruirEnvio(JNIEnv*, jobject, jlong alca) {
    if (alca == 0) return;
    NDIlib_send_destroy((NDIlib_send_instance_t)(intptr_t)alca);
}
