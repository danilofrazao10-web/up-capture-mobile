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
typedef void* NDIlib_find_instance_t;
typedef void* NDIlib_recv_instance_t;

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
// NV12 (Y plane + UV intercalado) - formato que a câmera manda, sem
// precisar converter pixel a pixel no celular (mais leve que RGBA).
static const int NDI_FOURCC_NV12 = 'N' | ('V' << 8) | ('1' << 16) | ((int)'2' << 24);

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

struct NDIlib_metadata_frame_t {
    int length;
    int64_t timecode;
    char* p_data;
};

struct NDIlib_source_t {
    const char* p_ndi_name;
    const char* p_url_address;
};

struct NDIlib_find_create_t {
    bool show_local_sources;
    const char* p_groups;
    const char* p_extra_ips;
};

enum NDIlib_recv_color_format_e {
    NDIlib_recv_color_format_BGRX_BGRA = 0,
    NDIlib_recv_color_format_UYVY_BGRA = 1,
    NDIlib_recv_color_format_RGBX_RGBA = 2,
    NDIlib_recv_color_format_UYVY_RGBA = 3,
    NDIlib_recv_color_format_fastest = 100,
    NDIlib_recv_color_format_best = 101
};

enum NDIlib_recv_bandwidth_e {
    NDIlib_recv_bandwidth_metadata_only = -10,
    NDIlib_recv_bandwidth_audio_only = 10,
    NDIlib_recv_bandwidth_lowest = 0,
    NDIlib_recv_bandwidth_highest = 100
};

struct NDIlib_recv_create_v3_t {
    NDIlib_source_t source_to_connect_to;
    NDIlib_recv_color_format_e color_format;
    NDIlib_recv_bandwidth_e bandwidth;
    bool allow_video_fields;
    const char* p_ndi_recv_name;
};

enum NDIlib_frame_type_e {
    NDIlib_frame_type_none = 0,
    NDIlib_frame_type_video = 1,
    NDIlib_frame_type_audio = 2,
    NDIlib_frame_type_metadata = 3,
    NDIlib_frame_type_error = 4,
    NDIlib_frame_type_status_change = 100
};

bool NDIlib_initialize();

NDIlib_send_instance_t NDIlib_send_create(const NDIlib_send_create_t*);
void NDIlib_send_destroy(NDIlib_send_instance_t);
void NDIlib_send_send_video_v2(NDIlib_send_instance_t, const NDIlib_video_frame_v2_t*);
void NDIlib_send_send_audio_v2(NDIlib_send_instance_t, const NDIlib_audio_frame_v2_t*);

NDIlib_find_instance_t NDIlib_find_create_v2(const NDIlib_find_create_t*);
void NDIlib_find_destroy(NDIlib_find_instance_t);
bool NDIlib_find_wait_for_sources(NDIlib_find_instance_t, uint32_t timeout_ms);
const NDIlib_source_t* NDIlib_find_get_current_sources(NDIlib_find_instance_t, uint32_t* p_no_sources);

NDIlib_recv_instance_t NDIlib_recv_create_v3(const NDIlib_recv_create_v3_t*);
void NDIlib_recv_destroy(NDIlib_recv_instance_t);
NDIlib_frame_type_e NDIlib_recv_capture_v2(
    NDIlib_recv_instance_t, NDIlib_video_frame_v2_t*, NDIlib_audio_frame_v2_t*,
    NDIlib_metadata_frame_t*, uint32_t timeout_ms);
void NDIlib_recv_free_video_v2(NDIlib_recv_instance_t, const NDIlib_video_frame_v2_t*);
void NDIlib_recv_free_audio_v2(NDIlib_recv_instance_t, const NDIlib_audio_frame_v2_t*);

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

// ===================== ENVIO (fonte NDI deste celular) =====================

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

// Quadro de câmera: já chega do Kotlin como NV12 compacto (sem folga nas
// linhas), então o passo de linha é sempre igual à largura.
extern "C" JNIEXPORT void JNICALL
Java_com_upfire_upcapturemobile_NdiBridge_nativeMandarQuadroNV12(
    JNIEnv* env, jobject, jlong alca, jobject bufferDireto,
    jint largura, jint altura, jint fps) {
    if (alca == 0) return;
    auto envio = (NDIlib_send_instance_t)(intptr_t)alca;

    uint8_t* dados = (uint8_t*)env->GetDirectBufferAddress(bufferDireto);
    if (!dados) return;

    NDIlib_video_frame_v2_t quadro = {};
    quadro.xres = largura;
    quadro.yres = altura;
    quadro.FourCC = NDI_FOURCC_NV12;
    quadro.frame_rate_N = (fps > 0 ? fps : 30);
    quadro.frame_rate_D = 1;
    quadro.picture_aspect_ratio = (float)largura / (float)altura;
    quadro.frame_format_type = 1;
    quadro.p_data = dados;
    quadro.line_stride_in_bytes = largura;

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

// ===================== BUSCA (encontrar fontes NDI na rede) =====================

extern "C" JNIEXPORT jlong JNICALL
Java_com_upfire_upcapturemobile_NdiBridge_nativeFindCriar(JNIEnv*, jobject) {
    if (!g_ndiPronta) return 0;
    NDIlib_find_create_t config = {};
    config.show_local_sources = true;
    NDIlib_find_instance_t busca = NDIlib_find_create_v2(&config);
    if (!busca) LOGE("NDIlib_find_create_v2 retornou nulo");
    return (jlong)(intptr_t)busca;
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_com_upfire_upcapturemobile_NdiBridge_nativeFindListar(JNIEnv* env, jobject, jlong alcaBusca) {
    jclass classeString = env->FindClass("java/lang/String");
    if (alcaBusca == 0) return env->NewObjectArray(0, classeString, nullptr);
    auto busca = (NDIlib_find_instance_t)(intptr_t)alcaBusca;

    NDIlib_find_wait_for_sources(busca, 200);

    uint32_t numFontes = 0;
    const NDIlib_source_t* fontes = NDIlib_find_get_current_sources(busca, &numFontes);

    jobjectArray resultado = env->NewObjectArray((jsize)numFontes, classeString, nullptr);
    for (uint32_t i = 0; i < numFontes; i++) {
        const char* nome = fontes[i].p_ndi_name ? fontes[i].p_ndi_name : "";
        env->SetObjectArrayElement(resultado, (jsize)i, env->NewStringUTF(nome));
    }
    return resultado;
}

extern "C" JNIEXPORT void JNICALL
Java_com_upfire_upcapturemobile_NdiBridge_nativeFindDestruir(JNIEnv*, jobject, jlong alcaBusca) {
    if (alcaBusca == 0) return;
    NDIlib_find_destroy((NDIlib_find_instance_t)(intptr_t)alcaBusca);
}

// ===================== RECEPÇÃO (NDI Monitor) =====================

extern "C" JNIEXPORT jlong JNICALL
Java_com_upfire_upcapturemobile_NdiBridge_nativeRecvConectar(JNIEnv* env, jobject, jstring nomeFonte) {
    if (!g_ndiPronta) return 0;
    const char* nomeC = env->GetStringUTFChars(nomeFonte, nullptr);

    NDIlib_source_t fonte = {};
    fonte.p_ndi_name = nomeC;

    NDIlib_recv_create_v3_t config = {};
    config.source_to_connect_to = fonte;
    config.color_format = NDIlib_recv_color_format_RGBX_RGBA;
    config.bandwidth = NDIlib_recv_bandwidth_highest;
    config.allow_video_fields = false;
    config.p_ndi_recv_name = "UP Capture Mobile Monitor";

    NDIlib_recv_instance_t recepcao = NDIlib_recv_create_v3(&config);
    env->ReleaseStringUTFChars(nomeFonte, nomeC);

    if (!recepcao) LOGE("NDIlib_recv_create_v3 retornou nulo");
    return (jlong)(intptr_t)recepcao;
}

// Uma ÚNICA chamada nativa por iteração do loop de recepção (a API da NDI
// espera ser lida por UMA thread só, que recebe video OU audio a cada
// chamada - por isso não existem duas funções/threads brigando pelo mesmo
// recv). Devolve: 0 = nada nesse timeout, 1 = veio vídeo, 2 = veio áudio.
//
// Vídeo: copiado pra bufferVideo já em RGBA/RGBX (mesma ordem de bytes do
// Bitmap.Config.ARGB_8888 do Android); infoVideo[0]=largura, [1]=altura.
//
// Áudio: copiado (já intercalado por canal) pra bufferAudio; infoAudio[0]=
// taxa de amostragem, [1]=amostras por canal, [2]=numero de canais (1 ou 2;
// fontes com mais canais só mandam os 2 primeiros, pra simplificar o
// AudioTrack).
extern "C" JNIEXPORT jint JNICALL
Java_com_upfire_upcapturemobile_NdiBridge_nativeRecvCapturar(
    JNIEnv* env, jobject, jlong alcaRecv,
    jobject bufferVideo, jintArray infoVideo,
    jfloatArray bufferAudio, jintArray infoAudio,
    jint timeoutMs) {
    if (alcaRecv == 0) return 0;
    auto recepcao = (NDIlib_recv_instance_t)(intptr_t)alcaRecv;

    NDIlib_video_frame_v2_t quadroVideo = {};
    NDIlib_audio_frame_v2_t quadroAudio = {};
    NDIlib_metadata_frame_t quadroMeta = {};

    NDIlib_frame_type_e tipo = NDIlib_recv_capture_v2(
        recepcao, &quadroVideo, &quadroAudio, &quadroMeta, (uint32_t)timeoutMs);

    if (tipo == NDIlib_frame_type_video) {
        jint resultado = 0;
        jlong capacidade = env->GetDirectBufferCapacity(bufferVideo);
        uint8_t* destino = (uint8_t*)env->GetDirectBufferAddress(bufferVideo);
        long necessario = (long)quadroVideo.yres * (long)quadroVideo.line_stride_in_bytes;

        if (destino && quadroVideo.p_data && necessario > 0 && necessario <= capacidade) {
            memcpy(destino, quadroVideo.p_data, (size_t)necessario);
            jint info[2];
            info[0] = quadroVideo.line_stride_in_bytes / 4; // largura real em pixels
            info[1] = quadroVideo.yres;
            env->SetIntArrayRegion(infoVideo, 0, 2, info);
            resultado = 1;
        }
        NDIlib_recv_free_video_v2(recepcao, &quadroVideo);
        return resultado;
    }

    if (tipo == NDIlib_frame_type_audio) {
        jint resultado = 0;
        int canais = quadroAudio.no_channels > 2 ? 2 : quadroAudio.no_channels;
        if (canais < 1) canais = 1;
        int amostras = quadroAudio.no_samples;
        jlong capacidade = env->GetArrayLength(bufferAudio);

        if (quadroAudio.p_data && amostras > 0 && (long)amostras * canais <= capacidade) {
            jfloat* destino = env->GetFloatArrayElements(bufferAudio, nullptr);
            int passoCanalEmFloats = quadroAudio.channel_stride_in_bytes / (int)sizeof(float);
            for (int i = 0; i < amostras; i++) {
                for (int c = 0; c < canais; c++) {
                    destino[i * canais + c] = quadroAudio.p_data[c * passoCanalEmFloats + i];
                }
            }
            env->ReleaseFloatArrayElements(bufferAudio, destino, 0);
            jint info[3];
            info[0] = quadroAudio.sample_rate;
            info[1] = amostras;
            info[2] = canais;
            env->SetIntArrayRegion(infoAudio, 0, 3, info);
            resultado = 2;
        }
        NDIlib_recv_free_audio_v2(recepcao, &quadroAudio);
        return resultado;
    }

    return 0;
}

extern "C" JNIEXPORT void JNICALL
Java_com_upfire_upcapturemobile_NdiBridge_nativeRecvDestruir(JNIEnv*, jobject, jlong alcaRecv) {
    if (alcaRecv == 0) return;
    NDIlib_recv_destroy((NDIlib_recv_instance_t)(intptr_t)alcaRecv);
}
