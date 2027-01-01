cmake_minimum_required(VERSION 3.22.1)
project(upndijni)

# libndi.so vem pronta do SDK oficial da NDI (baixado pelo usuário em
# ndi.video) e já está em app/src/main/jniLibs/<abi>/libndi.so - o Gradle
# empacota ela sozinho no APK. Aqui só dizemos ao linker que ela existe,
# pra gente poder chamar as funções direto (sem dlopen/dlsym).
add_library(ndi SHARED IMPORTED)
set_target_properties(ndi PROPERTIES
    IMPORTED_LOCATION "${CMAKE_SOURCE_DIR}/../jniLibs/${ANDROID_ABI}/libndi.so")

add_library(upndijni SHARED ndi_jni.cpp)

find_library(log-lib log)

target_link_libraries(upndijni ndi ${log-lib})
