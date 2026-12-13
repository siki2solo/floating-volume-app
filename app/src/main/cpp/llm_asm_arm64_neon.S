#if defined(__aarch64__)
.text
.align 4

/*
 * float ferrite_asm_q8_0_vec_dot(
 *     const void* q8_weights,     // x0: array of 34-byte Q8_0 blocks [fp16 d, int8 qs[32]]
 *     const void* q8_activations, // x1: array of 34-byte Q8_0 blocks [fp16 d, int8 qs[32]]
 *     int64_t num_blocks          // x2: number of 32-element blocks
 * )
 *
 * Baseline ARMv8.0-A NEON (ASIMD) Q8_0 dot product inspired by alesha-pro/llm.asm.
 * Overflow-safe widening int8 -> int16 -> int32 accumulation using only caller-saved
 * registers (x0-x2, v0-v2, v16-v22) with zero stack frame overhead.
 */
.global ferrite_asm_q8_0_vec_dot
.type ferrite_asm_q8_0_vec_dot, %function
ferrite_asm_q8_0_vec_dot:
    fmov    s0, wzr
    cmp     x2, #0
    b.le    .Lq8_done

.Lq8_loop:
    // Load FP16 block scales from weight and activation Q8_0 blocks
    ldr     h1, [x0], #2
    ldr     h2, [x1], #2
    fcvt    s1, h1
    fcvt    s2, h2
    fmul    s1, s1, s2

    // Load 32 signed int8 weights and 32 signed int8 activations
    ld1     {v16.16b, v17.16b}, [x0], #32
    ld1     {v18.16b, v19.16b}, [x1], #32

    // Overflow-proof widening multiply-accumulate: 8x8 -> 16 -> pairwise 32-bit sum
    smull   v20.8h, v16.8b, v18.8b
    saddlp  v22.4s, v20.8h

    smull2  v21.8h, v16.16b, v18.16b
    sadalp  v22.4s, v21.8h

    smull   v20.8h, v17.8b, v19.8b
    sadalp  v22.4s, v20.8h

    smull2  v21.8h, v17.16b, v19.16b
    sadalp  v22.4s, v21.8h

    // Horizontal int32 sum -> float -> fused multiply-add with (d_w * d_a)
    addv    s2, v22.4s
    scvtf   s2, s2
    fmadd   s0, s2, s1, s0

    subs    x2, x2, #1
    b.ne    .Lq8_loop

.Lq8_done:
    ret
.size ferrite_asm_q8_0_vec_dot, .-ferrite_asm_q8_0_vec_dot

/*
 * float ferrite_asm_q4_0_vec_dot(
 *     const void* q4_weights,     // x0: array of 18-byte Q4_0 blocks [fp16 d, uint8 qs[16]]
 *     const void* q8_activations, // x1: array of 34-byte Q8_0 blocks [fp16 d, int8 qs[32]]
 *     int64_t num_blocks          // x2: number of 32-element blocks
 * )
 *
 * Baseline ARMv8.0-A NEON (ASIMD) Q4_0 x Q8_0 dot product following GGML's
 * split-half nibble layout (low nibbles -> 0..15, high nibbles -> 16..31).
 */
.global ferrite_asm_q4_0_vec_dot
.type ferrite_asm_q4_0_vec_dot, %function
ferrite_asm_q4_0_vec_dot:
    fmov    s0, wzr
    cmp     x2, #0
    b.le    .Lq4_done

    movi    v24.16b, #0x0f
    movi    v25.16b, #8

.Lq4_loop:
    ldr     h1, [x0], #2
    ldr     h2, [x1], #2
    fcvt    s1, h1
    fcvt    s3, h2
    fmul    s1, s1, s3

    // Load 16 packed Q4_0 bytes and unpack into two signed int8 vectors (0..15, 16..31)
    ld1     {v16.16b}, [x0], #16
    and     v17.16b, v16.16b, v24.16b
    ushr    v18.16b, v16.16b, #4
    sub     v17.16b, v17.16b, v25.16b
    sub     v18.16b, v18.16b, v25.16b

    // Load 32 signed int8 activations
    ld1     {v19.16b, v20.16b}, [x1], #32

    // Overflow-proof widening multiply-accumulate: 8x8 -> 16 -> pairwise 32-bit sum
    smull   v21.8h, v17.8b, v19.8b
    saddlp  v23.4s, v21.8h

    smull2  v22.8h, v17.16b, v19.16b
    sadalp  v23.4s, v22.8h

    smull   v21.8h, v18.8b, v20.8b
    sadalp  v23.4s, v21.8h

    smull2  v22.8h, v18.16b, v20.16b
    sadalp  v23.4s, v22.8h

    addv    s2, v23.4s
    scvtf   s2, s2
    fmadd   s0, s2, s1, s0

    subs    x2, x2, #1
    b.ne    .Lq4_loop

.Lq4_done:
    ret
.size ferrite_asm_q4_0_vec_dot, .-ferrite_asm_q4_0_vec_dot

/*
 * float ferrite_asm_f32_vec_dot(const float* a, const float* b, int64_t n)
 *
 * Vectorized 4-wide FP32 NEON FMLA dot product for attention scores & F32 projections.
 */
.global ferrite_asm_f32_vec_dot
.type ferrite_asm_f32_vec_dot, %function
ferrite_asm_f32_vec_dot:
    movi    v0.4s, #0
    cmp     x2, #0
    b.le    .Lfdot_done

    lsr     x3, x2, #2
    cbz     x3, .Lfdot_tail

.Lfdot_vec:
    ld1     {v1.4s}, [x0], #16
    ld1     {v2.4s}, [x1], #16
    fmla    v0.4s, v1.4s, v2.4s
    subs    x3, x3, #1
    b.ne    .Lfdot_vec

.Lfdot_tail:
    faddp   v0.4s, v0.4s, v0.4s
    faddp   s0, v0.2s
    and     x3, x2, #3
    cbz     x3, .Lfdot_done

.Lfdot_rem:
    ldr     s1, [x0], #4
    ldr     s2, [x1], #4
    fmadd   s0, s1, s2, s0
    subs    x3, x3, #1
    b.ne    .Lfdot_rem

.Lfdot_done:
    ret
.size ferrite_asm_f32_vec_dot, .-ferrite_asm_f32_vec_dot

/*
 * void ferrite_asm_rmsnorm_f32(
 *     float* out,          // x0
 *     const float* x,      // x1
 *     const float* weight, // x2
 *     int64_t n,           // x3
 *     float eps            // s0
 * )
 *
 * Vectorized ARM64 NEON RMSNorm kernel (4-wide FP32 FMLA + reciprocal RMS scaling).
 */
.global ferrite_asm_rmsnorm_f32
.type ferrite_asm_rmsnorm_f32, %function
ferrite_asm_rmsnorm_f32:
    cmp     x3, #0
    b.le    .Lrms_done

    movi    v1.4s, #0
    mov     x4, x1
    lsr     x5, x3, #2
    cbz     x5, .Lrms_ss_tail

.Lrms_ss_vec:
    ld1     {v2.4s}, [x4], #16
    fmla    v1.4s, v2.4s, v2.4s
    subs    x5, x5, #1
    b.ne    .Lrms_ss_vec

.Lrms_ss_tail:
    faddp   v1.4s, v1.4s, v1.4s
    faddp   s1, v1.2s
    and     x5, x3, #3
    cbz     x5, .Lrms_scale

.Lrms_ss_rem:
    ldr     s2, [x4], #4
    fmadd   s1, s2, s2, s1
    subs    x5, x5, #1
    b.ne    .Lrms_ss_rem

.Lrms_scale:
    scvtf   s2, x3
    fdiv    s1, s1, s2
    fadd    s1, s1, s0
    fsqrt   s1, s1
    fmov    s2, #1.0
    fdiv    s1, s2, s1
    dup     v1.4s, v1.s[0]

    mov     x4, x0
    mov     x5, x1
    mov     x6, x2
    lsr     x7, x3, #2
    cbz     x7, .Lrms_out_tail

.Lrms_out_vec:
    ld1     {v2.4s}, [x5], #16
    ld1     {v3.4s}, [x6], #16
    fmul    v2.4s, v2.4s, v1.4s
    fmul    v2.4s, v2.4s, v3.4s
    st1     {v2.4s}, [x4], #16
    subs    x7, x7, #1
    b.ne    .Lrms_out_vec

.Lrms_out_tail:
    and     x7, x3, #3
    cbz     x7, .Lrms_done

.Lrms_out_rem:
    ldr     s2, [x5], #4
    ldr     s3, [x6], #4
    fmul    s2, s2, s1
    fmul    s2, s2, s3
    str     s2, [x4], #4
    subs    x7, x7, #1
    b.ne    .Lrms_out_rem

.Lrms_done:
    ret
.size ferrite_asm_rmsnorm_f32, .-ferrite_asm_rmsnorm_f32

/*
 * void ferrite_asm_vec_mul_f32(float* out, const float* a, const float* b, int64_t n)
 *
 * Vectorized ARM64 NEON elementwise product used for SwiGLU gate * up projections.
 */
.global ferrite_asm_vec_mul_f32
.type ferrite_asm_vec_mul_f32, %function
ferrite_asm_vec_mul_f32:
    cmp     x3, #0
    b.le    .Lmul_done

    lsr     x4, x3, #2
    cbz     x4, .Lmul_tail

.Lmul_vec:
    ld1     {v0.4s}, [x1], #16
    ld1     {v1.4s}, [x2], #16
    fmul    v0.4s, v0.4s, v1.4s
    st1     {v0.4s}, [x0], #16
    subs    x4, x4, #1
    b.ne    .Lmul_vec

.Lmul_tail:
    and     x4, x3, #3
    cbz     x4, .Lmul_done

.Lmul_rem:
    ldr     s0, [x1], #4
    ldr     s1, [x2], #4
    fmul    s0, s0, s1
    str     s0, [x0], #4
    subs    x4, x4, #1
    b.ne    .Lmul_rem

.Lmul_done:
    ret
.size ferrite_asm_vec_mul_f32, .-ferrite_asm_vec_mul_f32

/*
 * float ferrite_asm_f16_vec_dot(const uint16_t* f16_weights, const float* x, int64_t n)
 *
 * Baseline ARMv8.0-A NEON FP16->FP32 (FCVTL) 4-wide dot product.
 */
.global ferrite_asm_f16_vec_dot
.type ferrite_asm_f16_vec_dot, %function
ferrite_asm_f16_vec_dot:
    movi    v0.4s, #0
    cmp     x2, #0
    b.le    .Lf16_done

    lsr     x3, x2, #2
    cbz     x3, .Lf16_tail

.Lf16_vec:
    ldr     d1, [x0], #8
    fcvtl   v1.4s, v1.4h
    ld1     {v2.4s}, [x1], #16
    fmla    v0.4s, v1.4s, v2.4s
    subs    x3, x3, #1
    b.ne    .Lf16_vec

.Lf16_tail:
    faddp   v0.4s, v0.4s, v0.4s
    faddp   s0, v0.2s
    and     x3, x2, #3
    cbz     x3, .Lf16_done

.Lf16_rem:
    ldr     h1, [x0], #2
    fcvt    s1, h1
    ldr     s2, [x1], #4
    fmadd   s0, s1, s2, s0
    subs    x3, x3, #1
    b.ne    .Lf16_rem

.Lf16_done:
    ret
.size ferrite_asm_f16_vec_dot, .-ferrite_asm_f16_vec_dot

/*
 * float ferrite_asm_q4_k_vec_dot(
 *     const void* q4_k_weights,   // x0: 144-byte Q4_K super-blocks
 *     const void* q8_activations, // x1: 8 * 34-byte Q8_0 blocks per super-block
 *     int64_t num_super_blocks    // x2: number of 256-weight super-blocks
 * )
 *
 * Baseline ARMv8.0-A NEON Q4_K x Q8_0 dot product using caller-saved registers only.
 */
.global ferrite_asm_q4_k_vec_dot
.type ferrite_asm_q4_k_vec_dot, %function
ferrite_asm_q4_k_vec_dot:
    fmov    s0, wzr
    cmp     x2, #0
    b.le    .Lq4k_done

    movi    v24.16b, #0x0f

.Lq4k_loop:
    ldr     h1, [x0, #0]
    ldr     h2, [x0, #2]
    fcvt    s1, h1
    fcvt    s2, h2
    add     x3, x0, #4
    add     x0, x0, #16
    mov     x4, #0

.Lq4k_chunk:
    cmp     x4, #4
    b.ge    .Lq4k_scales_hi

    add     x9, x3, x4
    ldrb    w5, [x9, #0]
    ldrb    w6, [x9, #4]
    ldrb    w7, [x9, #1]
    ldrb    w8, [x9, #5]
    and     w5, w5, #63
    and     w6, w6, #63
    and     w7, w7, #63
    and     w8, w8, #63
    b       .Lq4k_math

.Lq4k_scales_hi:
    add     x9, x3, x4
    ldrb    w10, [x9, #4]
    ldrb    w11, [x9, #-4]
    ldrb    w12, [x9, #0]
    and     w5, w10, #0x0f
    lsr     w11, w11, #6
    orr     w5, w5, w11, lsl #4
    lsr     w6, w10, #4
    lsr     w12, w12, #6
    orr     w6, w6, w12, lsl #4

    ldrb    w10, [x9, #5]
    ldrb    w11, [x9, #-3]
    ldrb    w12, [x9, #1]
    and     w7, w10, #0x0f
    lsr     w11, w11, #6
    orr     w7, w7, w11, lsl #4
    lsr     w8, w10, #4
    lsr     w12, w12, #6
    orr     w8, w8, w12, lsl #4

.Lq4k_math:
    ld1     {v16.16b, v17.16b}, [x0], #32
    and     v18.16b, v16.16b, v24.16b
    and     v19.16b, v17.16b, v24.16b
    ushr    v20.16b, v16.16b, #4
    ushr    v21.16b, v17.16b, #4

    // Sub-block 0 (low nibbles, w5=sc0, w6=m0)
    ldr     h3, [x1], #2
    fcvt    s3, h3
    ld1     {v22.16b, v23.16b}, [x1], #32
    smull   v25.8h, v18.8b, v22.8b
    saddlp  v27.4s, v25.8h
    smull2  v26.8h, v18.16b, v22.16b
    sadalp  v27.4s, v26.8h
    smull   v25.8h, v19.8b, v23.8b
    sadalp  v27.4s, v25.8h
    smull2  v26.8h, v19.16b, v23.16b
    sadalp  v27.4s, v26.8h
    addv    s4, v27.4s
    scvtf   s4, s4

    saddlp  v28.8h, v22.16b
    sadalp  v28.8h, v23.16b
    saddlp  v28.4s, v28.8h
    addv    s5, v28.4s
    scvtf   s5, s5

    scvtf   s6, w5
    fmul    s6, s6, s1
    scvtf   s7, w6
    fmul    s7, s7, s2
    fmul    s4, s4, s6
    fmul    s5, s5, s7
    fsub    s4, s4, s5
    fmadd   s0, s4, s3, s0

    // Sub-block 1 (high nibbles, w7=sc1, w8=m1)
    ldr     h3, [x1], #2
    fcvt    s3, h3
    ld1     {v22.16b, v23.16b}, [x1], #32
    smull   v25.8h, v20.8b, v22.8b
    saddlp  v27.4s, v25.8h
    smull2  v26.8h, v20.16b, v22.16b
    sadalp  v27.4s, v26.8h
    smull   v25.8h, v21.8b, v23.8b
    sadalp  v27.4s, v25.8h
    smull2  v26.8h, v21.16b, v23.16b
    sadalp  v27.4s, v26.8h
    addv    s4, v27.4s
    scvtf   s4, s4

    saddlp  v28.8h, v22.16b
    sadalp  v28.8h, v23.16b
    saddlp  v28.4s, v28.8h
    addv    s5, v28.4s
    scvtf   s5, s5

    scvtf   s6, w7
    fmul    s6, s6, s1
    scvtf   s7, w8
    fmul    s7, s7, s2
    fmul    s4, s4, s6
    fmul    s5, s5, s7
    fsub    s4, s4, s5
    fmadd   s0, s4, s3, s0

    add     x4, x4, #2
    cmp     x4, #8
    b.lt    .Lq4k_chunk

    subs    x2, x2, #1
    b.ne    .Lq4k_loop

.Lq4k_done:
    ret
.size ferrite_asm_q4_k_vec_dot, .-ferrite_asm_q4_k_vec_dot

/*
 * float ferrite_asm_q6_k_vec_dot(
 *     const void* q6_k_weights,   // x0: 210-byte Q6_K super-blocks
 *     const void* q8_activations, // x1: 8 * 34-byte Q8_0 blocks per super-block
 *     int64_t num_super_blocks    // x2: number of 256-weight super-blocks
 * )
 *
 * Baseline ARMv8.0-A NEON Q6_K x Q8_0 dot product using caller-saved registers only.
 */
.global ferrite_asm_q6_k_vec_dot
.type ferrite_asm_q6_k_vec_dot, %function
ferrite_asm_q6_k_vec_dot:
    fmov    s0, wzr
    cmp     x2, #0
    b.le    .Lq6k_done

    movi    v29.16b, #0x0f
    movi    v30.16b, #0x03
    movi    v31.16b, #32

.Lq6k_loop:
    ldrh    w9, [x0, #208]
    fmov    s1, w9
    fcvt    s1, h1
    add     x3, x0, #128
    add     x4, x0, #192
    mov     x5, #2

.Lq6k_half:
    ld1     {v16.16b, v17.16b}, [x0], #32
    ld1     {v18.16b, v19.16b}, [x0], #32
    ld1     {v20.16b, v21.16b}, [x3], #32

    // Group 1: ql[0..31] & 0x0F | (qh[0..31] & 0x03) << 4 - 32
    and     v22.16b, v16.16b, v29.16b
    and     v24.16b, v20.16b, v30.16b
    shl     v24.16b, v24.16b, #4
    orr     v22.16b, v22.16b, v24.16b
    sub     v22.16b, v22.16b, v31.16b

    and     v23.16b, v17.16b, v29.16b
    and     v24.16b, v21.16b, v30.16b
    shl     v24.16b, v24.16b, #4
    orr     v23.16b, v23.16b, v24.16b
    sub     v23.16b, v23.16b, v31.16b

    ldr     h2, [x1], #2
    fcvt    s2, h2
    ld1     {v24.16b, v25.16b}, [x1], #32
    smull   v26.8h, v22.8b, v24.8b
    saddlp  v28.4s, v26.8h
    smull2  v27.8h, v22.16b, v24.16b
    sadalp  v28.4s, v27.8h
    addv    s4, v28.4s
    fmov    w8, s4
    smull   v26.8h, v23.8b, v25.8b
    saddlp  v28.4s, v26.8h
    smull2  v27.8h, v23.16b, v25.16b
    sadalp  v28.4s, v27.8h
    addv    s5, v28.4s
    fmov    w9, s5
    ldrsb   w6, [x4, #0]
    ldrsb   w7, [x4, #1]
    mul     w8, w8, w6
    madd    w8, w9, w7, w8
    scvtf   s4, w8
    fmul    s2, s2, s1
    fmadd   s0, s4, s2, s0

    // Group 2: ql[32..63] & 0x0F | ((qh[0..31] >> 2) & 0x03) << 4 - 32
    and     v22.16b, v18.16b, v29.16b
    ushr    v24.16b, v20.16b, #2
    and     v24.16b, v24.16b, v30.16b
    shl     v24.16b, v24.16b, #4
    orr     v22.16b, v22.16b, v24.16b
    sub     v22.16b, v22.16b, v31.16b

    and     v23.16b, v19.16b, v29.16b
    ushr    v24.16b, v21.16b, #2
    and     v24.16b, v24.16b, v30.16b
    shl     v24.16b, v24.16b, #4
    orr     v23.16b, v23.16b, v24.16b
    sub     v23.16b, v23.16b, v31.16b

    ldr     h2, [x1], #2
    fcvt    s2, h2
    ld1     {v24.16b, v25.16b}, [x1], #32
    smull   v26.8h, v22.8b, v24.8b
    saddlp  v28.4s, v26.8h
    smull2  v27.8h, v22.16b, v24.16b
    sadalp  v28.4s, v27.8h
    addv    s4, v28.4s
    fmov    w8, s4
    smull   v26.8h, v23.8b, v25.8b
    saddlp  v28.4s, v26.8h
    smull2  v27.8h, v23.16b, v25.16b
    sadalp  v28.4s, v27.8h
    addv    s5, v28.4s
    fmov    w9, s5
    ldrsb   w6, [x4, #2]
    ldrsb   w7, [x4, #3]
    mul     w8, w8, w6
    madd    w8, w9, w7, w8
    scvtf   s4, w8
    fmul    s2, s2, s1
    fmadd   s0, s4, s2, s0

    // Group 3: (ql[0..31] >> 4) | ((qh[0..31] >> 4) & 0x03) << 4 - 32
    ushr    v22.16b, v16.16b, #4
    ushr    v24.16b, v20.16b, #4
    and     v24.16b, v24.16b, v30.16b
    shl     v24.16b, v24.16b, #4
    orr     v22.16b, v22.16b, v24.16b
    sub     v22.16b, v22.16b, v31.16b

    ushr    v23.16b, v17.16b, #4
    ushr    v24.16b, v21.16b, #4
    and     v24.16b, v24.16b, v30.16b
    shl     v24.16b, v24.16b, #4
    orr     v23.16b, v23.16b, v24.16b
    sub     v23.16b, v23.16b, v31.16b

    ldr     h2, [x1], #2
    fcvt    s2, h2
    ld1     {v24.16b, v25.16b}, [x1], #32
    smull   v26.8h, v22.8b, v24.8b
    saddlp  v28.4s, v26.8h
    smull2  v27.8h, v22.16b, v24.16b
    sadalp  v28.4s, v27.8h
    addv    s4, v28.4s
    fmov    w8, s4
    smull   v26.8h, v23.8b, v25.8b
    saddlp  v28.4s, v26.8h
    smull2  v27.8h, v23.16b, v25.16b
    sadalp  v28.4s, v27.8h
    addv    s5, v28.4s
    fmov    w9, s5
    ldrsb   w6, [x4, #4]
    ldrsb   w7, [x4, #5]
    mul     w8, w8, w6
    madd    w8, w9, w7, w8
    scvtf   s4, w8
    fmul    s2, s2, s1
    fmadd   s0, s4, s2, s0

    // Group 4: (ql[32..63] >> 4) | ((qh[0..31] >> 6) & 0x03) << 4 - 32
    ushr    v22.16b, v18.16b, #4
    ushr    v24.16b, v20.16b, #6
    and     v24.16b, v24.16b, v30.16b
    shl     v24.16b, v24.16b, #4
    orr     v22.16b, v22.16b, v24.16b
    sub     v22.16b, v22.16b, v31.16b

    ushr    v23.16b, v19.16b, #4
    ushr    v24.16b, v21.16b, #6
    and     v24.16b, v24.16b, v30.16b
    shl     v24.16b, v24.16b, #4
    orr     v23.16b, v23.16b, v24.16b
    sub     v23.16b, v23.16b, v31.16b

    ldr     h2, [x1], #2
    fcvt    s2, h2
    ld1     {v24.16b, v25.16b}, [x1], #32
    smull   v26.8h, v22.8b, v24.8b
    saddlp  v28.4s, v26.8h
    smull2  v27.8h, v22.16b, v24.16b
    sadalp  v28.4s, v27.8h
    addv    s4, v28.4s
    fmov    w8, s4
    smull   v26.8h, v23.8b, v25.8b
    saddlp  v28.4s, v26.8h
    smull2  v27.8h, v23.16b, v25.16b
    sadalp  v28.4s, v27.8h
    addv    s5, v28.4s
    fmov    w9, s5
    ldrsb   w6, [x4, #6]
    ldrsb   w7, [x4, #7]
    mul     w8, w8, w6
    madd    w8, w9, w7, w8
    scvtf   s4, w8
    fmul    s2, s2, s1
    fmadd   s0, s4, s2, s0

    add     x4, x4, #8
    subs    x5, x5, #1
    b.ne    .Lq6k_half

    add     x0, x0, #82
    subs    x2, x2, #1
    b.ne    .Lq6k_loop

.Lq6k_done:
    ret
.size ferrite_asm_q6_k_vec_dot, .-ferrite_asm_q6_k_vec_dot

.section .note.GNU-stack,"",%progbits
#endif
