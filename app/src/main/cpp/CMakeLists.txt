cmake_minimum_required(VERSION 3.22.1)
project(xperiaeq C CXX)

# Sumber asli JamesDSP (GPL) oleh James Fung (james34602), dikunci ke satu commit dan tidak diubah
include(FetchContent)
FetchContent_Declare(jamesdsp
    URL https://github.com/james34602/JamesDSPManager/archive/5aed6a4a9a4cb109e2d8246e103bb1578cb83cfb.tar.gz)
FetchContent_MakeAvailable(jamesdsp)
set(J ${jamesdsp_SOURCE_DIR}/Main/libjamesdsp/jni/jamesdsp)
set(N jdsp/Effects/eel2/numericSys)

# Daftar ini mengikuti Android.mk asli, tanpa jamesdsp.c (antarmuka AudioFlinger)
set(SOURCES cpthread.c jdsp/jdspController.c jdsp/binaryBlobs.c)
foreach(f spectralInterpolatorFloat ArbFIRGen digitalFilters TwoStageFFTConvolver interpolation generalProg)
    list(APPEND SOURCES jdsp/generalDSP/${f}.c)
endforeach()
foreach(f vdc vacuumTube stereoEnhancement reverb liveprogWrapper multimodalEQ dynamic dbb convolver1D crossfeed bs2b arbEqConv)
    list(APPEND SOURCES jdsp/Effects/${f}.c)
endforeach()
foreach(f s_str fft nseel-compiler nseel-ram y.tab)
    list(APPEND SOURCES jdsp/Effects/eel2/${f}.c)
endforeach()
foreach(f codelet FFTConvolver solvopt cpoly MersenneTwister quadprog
        libsamplerate/samplerate libsamplerate/src_sinc libsamplerate/src_linear
        FilterDesign/generalFdesign FilterDesign/cos_fib_paraunitary FilterDesign/polyphaseFilterbank
        FilterDesign/polyphaseASRC FilterDesign/eqnerror FilterDesign/firls
        SolveLinearSystem/inv SolveLinearSystem/pinv SolveLinearSystem/mldivide
        SolveLinearSystem/mrdivide SolveLinearSystem/qr_fact)
    list(APPEND SOURCES ${N}/${f}.c)
endforeach()
foreach(f atox constant cxaop cxbasic cxconstant cxconvf cxexp cxhypb cxidiv cxpow cxprcmp cxtrig hpaconf prcxpr
        print prxpr sfmod shift xadd xchcof xdiv xevtch xexp xfmod xfrac xhypb xivhypb xivtrg xlog xmul xneg
        xprcmp xpwr xsigerr xsqrt xtodbl xtoflt xtrig)
    list(APPEND SOURCES ${N}/HPFloat/${f}.c)
endforeach()
list(TRANSFORM SOURCES PREPEND ${J}/)

# Pustaka statis: hanya modul yang benar-benar dipakai yang ikut ditautkan
set(JFLAGS -O3 -ffast-math -fcommon -ffunction-sections -fdata-sections -fvisibility=hidden -w
    -Wno-implicit-function-declaration -Wno-incompatible-function-pointer-types
    -Wno-int-conversion -Wno-implicit-int -Wno-return-type)
add_library(jdsp STATIC ${SOURCES})
set_target_properties(jdsp PROPERTIES C_STANDARD 11 C_EXTENSIONS ON POSITION_INDEPENDENT_CODE ON)
target_include_directories(jdsp PUBLIC ${J} ${J}/jdsp)
target_compile_definitions(jdsp PUBLIC JAMESDSP_REFERENCE_IMPL)
target_compile_options(jdsp PRIVATE ${JFLAGS})

add_library(xperiaeq SHARED jni.cpp jdsp_engine.c hd_output.cpp)
set_target_properties(xperiaeq PROPERTIES C_STANDARD 11 C_EXTENSIONS ON CXX_STANDARD 17)
set_source_files_properties(jdsp_engine.c PROPERTIES COMPILE_OPTIONS "-w;-fcommon")
target_compile_options(xperiaeq PRIVATE -O3)
target_link_options(xperiaeq PRIVATE -Wl,--gc-sections)
target_link_libraries(xperiaeq jdsp log m OpenSLES)
