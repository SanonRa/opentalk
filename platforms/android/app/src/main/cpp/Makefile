CC = gcc
CXX = g++
INC = -I. -Iggml/include -Iggml/src -Iggml/src/ggml-cpu
DEFS = -DGGML_USE_CPU -DGGML_VERSION=\"0.9.4\" -DGGML_COMMIT=\"233fe1fc9b48a09e361d3594520838ca266537fe\" -DWHISPER_VERSION=\"1.7.4\" -DNDEBUG -DOPENTALK_HOST_TEST=1
SIMD = -O3 -ffast-math -fno-finite-math-only -D_GNU_SOURCE -funroll-loops -fPIC -pthread -msse4.2 -mavx -mavx2 -mfma -mf16c
CFLAGS = -std=gnu11 $(SIMD) $(DEFS) $(INC)
CXXFLAGS = -std=c++17 $(SIMD) $(DEFS) $(INC)
PAGE_ALIGN_LDFLAGS = -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384
LDFLAGS = $(PAGE_ALIGN_LDFLAGS) -pthread -ldl -lm

C_SRCS = \
	ggml/src/ggml.c \
	ggml/src/ggml-alloc.c \
	ggml/src/ggml-quants.c \
	ggml/src/ggml-cpu/ggml-cpu.c \
	ggml/src/ggml-cpu/quants.c \
	ggml/src/ggml-cpu/arch/x86/quants.c

CXX_SRCS = \
	whisper.cpp \
	whisper_jni.cpp \
	ggml/src/ggml.cpp \
	ggml/src/ggml-backend.cpp \
	ggml/src/ggml-backend-reg.cpp \
	ggml/src/ggml-backend-meta.cpp \
	ggml/src/ggml-backend-dl.cpp \
	ggml/src/ggml-opt.cpp \
	ggml/src/ggml-threading.cpp \
	ggml/src/gguf.cpp \
	ggml/src/ggml-cpu/ggml-cpu.cpp \
	ggml/src/ggml-cpu/repack.cpp \
	ggml/src/ggml-cpu/ops.cpp \
	ggml/src/ggml-cpu/vec.cpp \
	ggml/src/ggml-cpu/unary-ops.cpp \
	ggml/src/ggml-cpu/binary-ops.cpp \
	ggml/src/ggml-cpu/traits.cpp \
	ggml/src/ggml-cpu/hbm.cpp \
	ggml/src/ggml-cpu/llamafile/sgemm.cpp \
	ggml/src/ggml-cpu/amx/amx.cpp \
	ggml/src/ggml-cpu/amx/mmq.cpp \
	ggml/src/ggml-cpu/arch/x86/cpu-feats.cpp \
	ggml/src/ggml-cpu/arch/x86/repack.cpp

BUILD_DIR ?= ../../../../build/host-native

C_OBJS = $(patsubst %.c,$(BUILD_DIR)/obj/%.c.o,$(C_SRCS))
CXX_OBJS = $(patsubst %.cpp,$(BUILD_DIR)/obj/%.cpp.o,$(CXX_SRCS))
ALL_OBJS = $(C_OBJS) $(CXX_OBJS)

all: $(BUILD_DIR)/libopentalk_whisper_jni.so $(BUILD_DIR)/whisper_quantize $(BUILD_DIR)/test_opentalk_native_asr

$(BUILD_DIR)/obj/%.c.o: %.c
	@mkdir -p $(dir $@)
	$(CC) $(CFLAGS) -c $< -o $@

$(BUILD_DIR)/obj/%.cpp.o: %.cpp
	@mkdir -p $(dir $@)
	$(CXX) $(CXXFLAGS) -c $< -o $@

$(BUILD_DIR)/libopentalk_whisper_jni.so: $(ALL_OBJS)
	@mkdir -p $(dir $@)
	$(CXX) $(CXXFLAGS) -shared -o $@ $^ $(LDFLAGS)

$(BUILD_DIR)/whisper_quantize: quantize.cpp common.cpp common-ggml.cpp $(BUILD_DIR)/libopentalk_whisper_jni.so
	$(CXX) $(CXXFLAGS) -o $@ quantize.cpp common.cpp common-ggml.cpp -L$(BUILD_DIR) -lopentalk_whisper_jni -Wl,-rpath,'$$ORIGIN' $(LDFLAGS)

$(BUILD_DIR)/test_opentalk_native_asr: test_opentalk_native_asr.cpp $(BUILD_DIR)/libopentalk_whisper_jni.so
	$(CXX) $(CXXFLAGS) -DOPENTALK_HOST_TEST=1 -o $@ test_opentalk_native_asr.cpp -L$(BUILD_DIR) -lopentalk_whisper_jni -Wl,-rpath,'$$ORIGIN' $(LDFLAGS)

clean:
	rm -rf $(BUILD_DIR)
