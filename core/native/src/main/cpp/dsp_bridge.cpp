// SPDX-License-Identifier: LGPL-3.0-or-later
#include <jni.h>
#include <math.h>
#include <stdint.h>

#if defined(__aarch64__)
#include <arm_neon.h>
#define WHISP_HAS_NEON 1
#else
#define WHISP_HAS_NEON 0
#endif

namespace {
constexpr float kInvPcm16 = 1.0f / 32768.0f;

struct NightParams {
    float makeup;
    float threshold;
    float inv_threshold;
    float ceiling;
};

inline NightParams night_params_for(int32_t strength) {
    switch (strength) {
    case 1:
        return {1.22f, 0.22f, 1.0f / 0.22f, 0.85f};
    case 3:
        return {1.65f, 0.11f, 1.0f / 0.11f, 0.62f};
    default:
        return {1.42f, 0.16f, 1.0f / 0.16f, 0.75f};
    }
}

inline float sanitize_float(float v) { return isfinite(v) ? v : 0.0f; }

inline float flush_denormal(float v) { return (!isfinite(v) || fabsf(v) < 1e-20f) ? 0.0f : v; }

inline float clampf(float v, float lo, float hi) {
    v = sanitize_float(v);
    return v < lo ? lo : (v > hi ? hi : v);
}

inline float update_night_envelope(float peak, float attack_coeff, float release_coeff,
                                   float envelope) {
    float env = sanitize_float(envelope);
    peak = sanitize_float(peak);
    env += ((peak > env) ? attack_coeff : release_coeff) * (peak - env);
    return flush_denormal(env);
}

inline float night_gain_from_envelope(float env, const NightParams &params) {
    if (env <= params.threshold)
        return params.makeup;
    // 4:1 ratio: (env / threshold)^(1/4) == sqrt(sqrt(env / threshold)).
    const float compressed = params.threshold * sqrtf(sqrtf(env * params.inv_threshold));
    const float target = (compressed / env) * params.makeup;
    const float ceiling_gain = (env > 0.0001f) ? (params.ceiling / env) : params.makeup;
    return clampf(target < ceiling_gain ? target : ceiling_gain, 0.08f, params.makeup);
}

inline float soft_clip(float sample) {
    sample = sanitize_float(sample);
    const float a = fabsf(sample);
    if (a <= 0.85f)
        return sample;
    const float excess = a - 0.85f;
    const float shaped = 0.85f + 0.14f * (excess / (excess + 0.14f));
    return (sample >= 0.0f) ? shaped : -shaped;
}

#if WHISP_HAS_NEON
inline float32x4_t sanitize_float_neon(float32x4_t v) {
    const uint32x4_t finite = vcltq_f32(vabsq_f32(v), vdupq_n_f32(INFINITY));
    return vbslq_f32(finite, v, vdupq_n_f32(0.0f));
}

inline float32x4_t soft_clip_neon(float32x4_t x) {
    x = sanitize_float_neon(x);
    const float32x4_t zero = vdupq_n_f32(0.0f);
    const float32x4_t knee = vdupq_n_f32(0.85f);
    const float32x4_t span = vdupq_n_f32(0.14f);
    const float32x4_t abs_x = vabsq_f32(x);
    const uint32x4_t over = vcgtq_f32(abs_x, knee);
    if (vmaxvq_u32(over) == 0)
        return x;
    const float32x4_t excess = vmaxq_f32(vsubq_f32(abs_x, knee), zero);
    const float32x4_t denom = vaddq_f32(excess, span);
    const float32x4_t shaped = vmlaq_f32(knee, span, vdivq_f32(excess, denom));
    const uint32x4_t neg = vcltq_f32(x, zero);
    const float32x4_t signed_shaped = vbslq_f32(neg, vnegq_f32(shaped), shaped);
    return vbslq_f32(over, signed_shaped, x);
}
#endif

template <typename Sample> struct SampleTraits;

template <> struct SampleTraits<int16_t> {
    static inline float to_float(int16_t s) { return static_cast<float>(s) * kInvPcm16; }

    static inline int16_t from_float(float s) {
        long v = lroundf(clampf(s, -1.0f, 1.0f) * 32768.0f);
        if (v > 32767)
            v = 32767;
        else if (v < -32768)
            v = -32768;
        return static_cast<int16_t>(v);
    }

    static inline int16_t passthrough(int16_t s) { return s; }

    static inline int16_t avg(int16_t a, int16_t b) {
        const int32_t sum = static_cast<int32_t>(a) + static_cast<int32_t>(b);
        return static_cast<int16_t>((sum < 0 && (sum & 1)) ? (sum / 2 - 1) : (sum / 2));
    }

    static inline int32_t fast_mono_neon(const int16_t *in, int16_t *out, int32_t frames) {
        int32_t i = 0;
#if WHISP_HAS_NEON
        for (; i + 8 <= frames; i += 8) {
            int16x8x2_t lr = vld2q_s16(in + i * 2);
            int16x8_t m = vhaddq_s16(lr.val[0], lr.val[1]);
            int16x8x2_t out_lr = {{ m, m }};
            vst2q_s16(out + i * 2, out_lr);
        }
#else
        (void)in;
        (void)out;
        (void)frames;
#endif
        return i;
    }

    static inline int32_t fast_swap_neon(const int16_t *in, int16_t *out, int32_t frames) {
        int32_t i = 0;
#if WHISP_HAS_NEON
        for (; i + 8 <= frames; i += 8) {
            int16x8x2_t lr = vld2q_s16(in + i * 2);
            int16x8x2_t rl = {{ lr.val[1], lr.val[0] }};
            vst2q_s16(out + i * 2, rl);
        }
#else
        (void)in;
        (void)out;
        (void)frames;
#endif
        return i;
    }
    static inline int32_t fast_gain_balance_neon(const int16_t *in, int16_t *out, int32_t frames,
                                                 bool swap, bool mono, float l_mul, float r_mul) {
        int32_t i = 0;
#if WHISP_HAS_NEON
        const float32x4_t inv = vdupq_n_f32(kInvPcm16);
        const float32x4_t scale = vdupq_n_f32(32768.0f);
        const float32x4_t v_lm = vdupq_n_f32(l_mul);
        const float32x4_t v_rm = vdupq_n_f32(r_mul);
        const float32x4_t lo = vdupq_n_f32(-32768.0f);
        const float32x4_t hi = vdupq_n_f32(32767.0f);
        for (; i + 4 <= frames; i += 4) {
            int16x4x2_t lr = vld2_s16(in + i * 2);
            float32x4_t l = vmulq_f32(vcvtq_f32_s32(vmovl_s16(lr.val[0])), inv);
            float32x4_t r = vmulq_f32(vcvtq_f32_s32(vmovl_s16(lr.val[1])), inv);
            if (mono) {
                float32x4_t m = vaddq_f32(vmulq_n_f32(l, 0.5f), vmulq_n_f32(r, 0.5f));
                l = m;
                r = m;
            } else if (swap) {
                float32x4_t tmp = l;
                l = r;
                r = tmp;
            }
            l = soft_clip_neon(vmulq_f32(l, v_lm));
            r = soft_clip_neon(vmulq_f32(r, v_rm));
            int32x4_t il = vcvtnq_s32_f32(vmaxq_f32(lo, vminq_f32(hi, vmulq_f32(l, scale))));
            int32x4_t ir = vcvtnq_s32_f32(vmaxq_f32(lo, vminq_f32(hi, vmulq_f32(r, scale))));
            int16x4x2_t out_lr = {{ vqmovn_s32(il), vqmovn_s32(ir) }};
            vst2_s16(out + i * 2, out_lr);
        }
#else
        (void)in;
        (void)out;
        (void)frames;
        (void)swap;
        (void)mono;
        (void)l_mul;
        (void)r_mul;
#endif
        return i;
    }
};

template <> struct SampleTraits<float> {
    static inline float passthrough(float s) { return sanitize_float(s); }
    static inline float to_float(float s) { return sanitize_float(s); }
    static inline float from_float(float s) { return sanitize_float(s); }
    static inline float avg(float a, float b) {
        return sanitize_float(a) * 0.5f + sanitize_float(b) * 0.5f;
    }

    static inline int32_t fast_mono_neon(const float *in, float *out, int32_t frames) {
        int32_t i = 0;
#if WHISP_HAS_NEON
        for (; i + 4 <= frames; i += 4) {
            float32x4x2_t lr = vld2q_f32(in + i * 2);
            float32x4_t l = sanitize_float_neon(lr.val[0]);
            float32x4_t r = sanitize_float_neon(lr.val[1]);
            float32x4_t m = vaddq_f32(vmulq_n_f32(l, 0.5f), vmulq_n_f32(r, 0.5f));
            float32x4x2_t out_lr = {{ m, m }};
            vst2q_f32(out + i * 2, out_lr);
        }
#else
        (void)in;
        (void)out;
        (void)frames;
#endif
        return i;
    }

    static inline int32_t fast_swap_neon(const float *in, float *out, int32_t frames) {
        int32_t i = 0;
#if WHISP_HAS_NEON
        for (; i + 4 <= frames; i += 4) {
            float32x4x2_t lr = vld2q_f32(in + i * 2);
            float32x4x2_t rl = {{ sanitize_float_neon(lr.val[1]), sanitize_float_neon(lr.val[0]) }};
            vst2q_f32(out + i * 2, rl);
        }
#else
        (void)in;
        (void)out;
        (void)frames;
#endif
        return i;
    }

    static inline int32_t fast_gain_balance_neon(const float *in, float *out, int32_t frames,
                                                 bool swap, bool mono, float l_mul, float r_mul) {
        int32_t i = 0;
#if WHISP_HAS_NEON
        const float32x4_t v_lm = vdupq_n_f32(l_mul);
        const float32x4_t v_rm = vdupq_n_f32(r_mul);
        for (; i + 4 <= frames; i += 4) {
            float32x4x2_t lr = vld2q_f32(in + i * 2);
            float32x4_t l = sanitize_float_neon(lr.val[0]);
            float32x4_t r = sanitize_float_neon(lr.val[1]);
            if (mono) {
                float32x4_t m = vaddq_f32(vmulq_n_f32(l, 0.5f), vmulq_n_f32(r, 0.5f));
                l = m;
                r = m;
            } else if (swap) {
                float32x4_t tmp = l;
                l = r;
                r = tmp;
            }
            l = soft_clip_neon(vmulq_f32(l, v_lm));
            r = soft_clip_neon(vmulq_f32(r, v_rm));
            float32x4x2_t out_lr = {{ l, r }};
            vst2q_f32(out + i * 2, out_lr);
        }
#else
        (void)in;
        (void)out;
        (void)frames;
        (void)swap;
        (void)mono;
        (void)l_mul;
        (void)r_mul;
#endif
        return i;
    }
};

// state layout: [0]=envelope, [1]=hp_prev_in_l, [2]=hp_prev_out_l, [3]=hp_prev_in_r,
// [4]=hp_prev_out_r
template <typename Sample>
void process_stereo_impl(const Sample *in, Sample *out, int32_t frames, bool swap, bool mono,
                         int32_t night_strength, float balance, float gain_linear, float hp_coeff,
                         float attack_coeff, float release_coeff, float *state) {
    using Traits = SampleTraits<Sample>;
    const bool has_balance = fabsf(balance) > 0.005f;
    const bool has_gain = fabsf(gain_linear - 1.0f) > 0.005f;
    const bool has_hp = hp_coeff > 0.0f;
    const bool has_night = night_strength > 0;

    if (!has_night && !has_balance && !has_gain && !has_hp) {
        if (mono) {
            for (int32_t i = Traits::fast_mono_neon(in, out, frames); i < frames; ++i) {
                const Sample m = Traits::avg(in[i * 2], in[i * 2 + 1]);
                out[i * 2] = m;
                out[i * 2 + 1] = m;
            }
            return;
        }
        if (swap) {
            for (int32_t i = Traits::fast_swap_neon(in, out, frames); i < frames; ++i) {
                const Sample l = Traits::passthrough(in[i * 2]);
                const Sample r = Traits::passthrough(in[i * 2 + 1]);
                out[i * 2] = r;
                out[i * 2 + 1] = l;
            }
            return;
        }
        for (int32_t i = 0; i < frames; ++i) {
            out[i * 2] = Traits::passthrough(in[i * 2]);
            out[i * 2 + 1] = Traits::passthrough(in[i * 2 + 1]);
        }
        return;
    }

    const float left_mul = has_balance ? clampf(1.0f - balance, 0.0f, 1.0f) : 1.0f;
    const float right_mul = has_balance ? clampf(1.0f + balance, 0.0f, 1.0f) : 1.0f;
    if (!has_night && !has_hp) {
        const float l_scale = left_mul * (has_gain ? gain_linear : 1.0f);
        const float r_scale = right_mul * (has_gain ? gain_linear : 1.0f);
        for (int32_t i =
                 Traits::fast_gain_balance_neon(in, out, frames, swap, mono, l_scale, r_scale);
             i < frames; ++i) {
            float l = Traits::to_float(in[i * 2]);
            float r = Traits::to_float(in[i * 2 + 1]);
            if (mono) {
                l = r = l * 0.5f + r * 0.5f;
            } else if (swap) {
                const float tmp = l;
                l = r;
                r = tmp;
            }
            out[i * 2] = Traits::from_float(soft_clip(l * l_scale));
            out[i * 2 + 1] = Traits::from_float(soft_clip(r * r_scale));
        }
        return;
    }

    const NightParams params = night_params_for(night_strength);
    float env = sanitize_float(state[0]);
    float night_gain = params.makeup;
    float last_gain_env = -1.0f;
    float prev_in_l = sanitize_float(state[1]), prev_out_l = sanitize_float(state[2]);
    float prev_in_r = sanitize_float(state[3]), prev_out_r = sanitize_float(state[4]);

    for (int32_t i = 0; i < frames; ++i) {
        float l = Traits::to_float(in[i * 2]);
        float r = Traits::to_float(in[i * 2 + 1]);
        if (mono) {
            l = r = l * 0.5f + r * 0.5f;
        } else if (swap) {
            const float tmp = l;
            l = r;
            r = tmp;
        }
        if (has_hp) {
            const float yl = flush_denormal(hp_coeff * (prev_out_l + l - prev_in_l));
            const float yr = flush_denormal(hp_coeff * (prev_out_r + r - prev_in_r));
            prev_in_l = l;
            prev_out_l = yl;
            prev_in_r = r;
            prev_out_r = yr;
            l = yl;
            r = yr;
        }
        if (has_gain) {
            l *= gain_linear;
            r *= gain_linear;
        }
        if (has_night) {
            const float al = fabsf(l);
            const float ar = fabsf(r);
            env = update_night_envelope((al > ar) ? al : ar, attack_coeff, release_coeff, env);
            if ((i & 7) == 0 || env > last_gain_env * 1.08f ||
                (env <= params.threshold) != (last_gain_env <= params.threshold)) {
                night_gain = night_gain_from_envelope(env, params);
                last_gain_env = env;
            }
            l *= night_gain;
            r *= night_gain;
        }
        if (has_balance) {
            l *= left_mul;
            r *= right_mul;
        }
        out[i * 2] = Traits::from_float(soft_clip(l));
        out[i * 2 + 1] = Traits::from_float(soft_clip(r));
    }
    state[0] = flush_denormal(env);
    state[1] = flush_denormal(prev_in_l);
    state[2] = flush_denormal(prev_out_l);
    state[3] = flush_denormal(prev_in_r);
    state[4] = flush_denormal(prev_out_r);
}

template <typename Sample>
void process_mono_impl(const Sample *in, Sample *out, int32_t frames, int32_t night_strength,
                       float gain_linear, float hp_coeff, float attack_coeff, float release_coeff,
                       float *state) {
    using Traits = SampleTraits<Sample>;
    const bool has_gain = fabsf(gain_linear - 1.0f) > 0.005f;
    const bool has_hp = hp_coeff > 0.0f;
    const bool has_night = night_strength > 0;
    const NightParams params = night_params_for(night_strength);
    float env = sanitize_float(state[0]);
    float night_gain = params.makeup;
    float last_gain_env = -1.0f;
    float prev_in = sanitize_float(state[1]);
    float prev_out = sanitize_float(state[2]);

    for (int32_t i = 0; i < frames; ++i) {
        float x = Traits::to_float(in[i]);
        if (has_hp) {
            const float y = flush_denormal(hp_coeff * (prev_out + x - prev_in));
            prev_in = x;
            prev_out = y;
            x = y;
        }
        if (has_gain)
            x *= gain_linear;
        if (has_night) {
            env = update_night_envelope(fabsf(x), attack_coeff, release_coeff, env);
            if ((i & 7) == 0 || env > last_gain_env * 1.08f ||
                (env <= params.threshold) != (last_gain_env <= params.threshold)) {
                night_gain = night_gain_from_envelope(env, params);
                last_gain_env = env;
            }
            x *= night_gain;
        }
        out[i] = Traits::from_float(soft_clip(x));
    }
    state[0] = flush_denormal(env);
    state[1] = flush_denormal(prev_in);
    state[2] = flush_denormal(prev_out);
}

inline float clamp_finite(float v, float lo, float hi, float fallback) {
    if (!isfinite(v))
        return fallback;
    if (v < lo)
        return lo;
    if (v > hi)
        return hi;
    return v;
}

template <typename Sample>
inline bool valid_aligned_non_overlapping(const uint8_t *in_bytes, const uint8_t *out_bytes,
                                          jlong byte_len) {
    const uintptr_t in_u = reinterpret_cast<uintptr_t>(in_bytes);
    const uintptr_t out_u = reinterpret_cast<uintptr_t>(out_bytes);
    if ((in_u & (alignof(Sample) - 1)) != 0 || (out_u & (alignof(Sample) - 1)) != 0)
        return false;
    const uintptr_t len = static_cast<uintptr_t>(byte_len);
    if (in_u != out_u && in_u < out_u + len && out_u < in_u + len)
        return false;
    return true;
}

template <typename Sample>
jboolean jni_process_stereo(JNIEnv *env, jobject input_buf, jint in_pos, jobject output_buf,
                            jint out_pos, jint frames, jboolean swap, jboolean mono,
                            jint night_strength, jfloat balance, jfloat gain_linear,
                            jfloat hp_coeff, jfloat attack_coeff, jfloat release_coeff,
                            jfloatArray state_arr) {
    if (!input_buf || !output_buf || !state_arr || frames <= 0 || in_pos < 0 || out_pos < 0)
        return JNI_FALSE;
    if (env->GetArrayLength(state_arr) < 5)
        return JNI_FALSE;
    const jlong byte_len = static_cast<jlong>(frames) * static_cast<jlong>(sizeof(Sample) * 2);
    void *in_addr = env->GetDirectBufferAddress(input_buf);
    void *out_addr = env->GetDirectBufferAddress(output_buf);
    const jlong in_cap = env->GetDirectBufferCapacity(input_buf);
    const jlong out_cap = env->GetDirectBufferCapacity(output_buf);
    if (!in_addr || !out_addr || in_cap < static_cast<jlong>(in_pos) + byte_len ||
        out_cap < static_cast<jlong>(out_pos) + byte_len) {
        return JNI_FALSE;
    }
    const uint8_t *in_bytes = static_cast<const uint8_t *>(in_addr) + in_pos;
    uint8_t *out_bytes = static_cast<uint8_t *>(out_addr) + out_pos;
    if (!valid_aligned_non_overlapping<Sample>(in_bytes, out_bytes, byte_len))
        return JNI_FALSE;
    float state[5] = {0.0f, 0.0f, 0.0f, 0.0f, 0.0f};
    env->GetFloatArrayRegion(state_arr, 0, 5, state);
    if (env->ExceptionCheck())
        return JNI_FALSE;
    const float safe_balance = clamp_finite(balance, -1.0f, 1.0f, 0.0f);
    const float safe_gain = clamp_finite(gain_linear, 0.25f, 4.0f, 1.0f);
    const float safe_hp = clamp_finite(hp_coeff, 0.0f, 0.9999f, 0.0f);
    const float safe_attack = clamp_finite(attack_coeff, 0.0f, 1.0f, 0.0f);
    const float safe_release = clamp_finite(release_coeff, 0.0f, 1.0f, 0.0f);
    const auto *in_ptr = reinterpret_cast<const Sample *>(in_bytes);
    auto *out_ptr = reinterpret_cast<Sample *>(out_bytes);
    process_stereo_impl<Sample>(in_ptr, out_ptr, frames, swap == JNI_TRUE, mono == JNI_TRUE,
                                night_strength, safe_balance, safe_gain, safe_hp, safe_attack,
                                safe_release, state);
    env->SetFloatArrayRegion(state_arr, 0, 5, state);
    return env->ExceptionCheck() ? JNI_FALSE : JNI_TRUE;
}

template <typename Sample>
jboolean jni_process_mono(JNIEnv *env, jobject input_buf, jint in_pos, jobject output_buf,
                          jint out_pos, jint frames, jint night_strength, jfloat gain_linear,
                          jfloat hp_coeff, jfloat attack_coeff, jfloat release_coeff,
                          jfloatArray state_arr) {
    if (!input_buf || !output_buf || !state_arr || frames <= 0 || in_pos < 0 || out_pos < 0)
        return JNI_FALSE;
    if (env->GetArrayLength(state_arr) < 5)
        return JNI_FALSE;
    const jlong byte_len = static_cast<jlong>(frames) * static_cast<jlong>(sizeof(Sample));
    void *in_addr = env->GetDirectBufferAddress(input_buf);
    void *out_addr = env->GetDirectBufferAddress(output_buf);
    const jlong in_cap = env->GetDirectBufferCapacity(input_buf);
    const jlong out_cap = env->GetDirectBufferCapacity(output_buf);
    if (!in_addr || !out_addr || in_cap < static_cast<jlong>(in_pos) + byte_len ||
        out_cap < static_cast<jlong>(out_pos) + byte_len) {
        return JNI_FALSE;
    }
    const uint8_t *in_bytes = static_cast<const uint8_t *>(in_addr) + in_pos;
    uint8_t *out_bytes = static_cast<uint8_t *>(out_addr) + out_pos;
    if (!valid_aligned_non_overlapping<Sample>(in_bytes, out_bytes, byte_len))
        return JNI_FALSE;
    float state[5] = {0.0f, 0.0f, 0.0f, 0.0f, 0.0f};
    env->GetFloatArrayRegion(state_arr, 0, 5, state);
    if (env->ExceptionCheck())
        return JNI_FALSE;
    const float safe_gain = clamp_finite(gain_linear, 0.25f, 4.0f, 1.0f);
    const float safe_hp = clamp_finite(hp_coeff, 0.0f, 0.9999f, 0.0f);
    const float safe_attack = clamp_finite(attack_coeff, 0.0f, 1.0f, 0.0f);
    const float safe_release = clamp_finite(release_coeff, 0.0f, 1.0f, 0.0f);
    const auto *in_ptr = reinterpret_cast<const Sample *>(in_bytes);
    auto *out_ptr = reinterpret_cast<Sample *>(out_bytes);
    process_mono_impl<Sample>(in_ptr, out_ptr, frames, night_strength, safe_gain, safe_hp,
                              safe_attack, safe_release, state);
    env->SetFloatArrayRegion(state_arr, 0, 5, state);
    return env->ExceptionCheck() ? JNI_FALSE : JNI_TRUE;
}
} // namespace

extern "C" JNIEXPORT jboolean JNICALL Java_app_whisp_playback_DspNative_processPcm16Stereo(
    JNIEnv *env, jobject, jobject input_buf, jint in_pos, jobject output_buf, jint out_pos,
    jint frames, jboolean swap, jboolean mono, jint night_strength, jfloat balance,
    jfloat gain_linear, jfloat hp_coeff, jfloat attack_coeff, jfloat release_coeff,
    jfloatArray state_arr) {
    return jni_process_stereo<int16_t>(env, input_buf, in_pos, output_buf, out_pos, frames, swap,
                                       mono, night_strength, balance, gain_linear, hp_coeff,
                                       attack_coeff, release_coeff, state_arr);
}

extern "C" JNIEXPORT jboolean JNICALL Java_app_whisp_playback_DspNative_processPcmFloatStereo(
    JNIEnv *env, jobject, jobject input_buf, jint in_pos, jobject output_buf, jint out_pos,
    jint frames, jboolean swap, jboolean mono, jint night_strength, jfloat balance,
    jfloat gain_linear, jfloat hp_coeff, jfloat attack_coeff, jfloat release_coeff,
    jfloatArray state_arr) {
    return jni_process_stereo<float>(env, input_buf, in_pos, output_buf, out_pos, frames, swap,
                                     mono, night_strength, balance, gain_linear, hp_coeff,
                                     attack_coeff, release_coeff, state_arr);
}

extern "C" JNIEXPORT jboolean JNICALL Java_app_whisp_playback_DspNative_processPcm16Mono(
    JNIEnv *env, jobject, jobject input_buf, jint in_pos, jobject output_buf, jint out_pos,
    jint frames, jint night_strength, jfloat gain_linear, jfloat hp_coeff, jfloat attack_coeff,
    jfloat release_coeff, jfloatArray state_arr) {
    return jni_process_mono<int16_t>(env, input_buf, in_pos, output_buf, out_pos, frames,
                                     night_strength, gain_linear, hp_coeff, attack_coeff,
                                     release_coeff, state_arr);
}

extern "C" JNIEXPORT jboolean JNICALL Java_app_whisp_playback_DspNative_processPcmFloatMono(
    JNIEnv *env, jobject, jobject input_buf, jint in_pos, jobject output_buf, jint out_pos,
    jint frames, jint night_strength, jfloat gain_linear, jfloat hp_coeff, jfloat attack_coeff,
    jfloat release_coeff, jfloatArray state_arr) {
    return jni_process_mono<float>(env, input_buf, in_pos, output_buf, out_pos, frames,
                                   night_strength, gain_linear, hp_coeff, attack_coeff,
                                   release_coeff, state_arr);
}
