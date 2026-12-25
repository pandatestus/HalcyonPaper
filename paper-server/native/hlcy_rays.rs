// The rays of a TNT explosion for org.bukkit.craftbukkit.HlcyRays, called once per explosion.
// Finds the blocks that get destroyed exactly like the loop in Java (same numbers, same order), but follows 16 rays at once.
//
// Needs AVX-512 (AMD Zen 4 and newer, Intel servers), Java checks that before loading. Build after a change, Rust 1.101 or newer:
//   rustc --edition 2021 -O -C target-cpu=x86-64-v4 -C panic=abort --crate-type cdylib --target x86_64-unknown-linux-gnu -C linker=rust-lld -C linker-flavor=ld.lld -C strip=symbols -o hlcy_rays.so hlcy_rays.rs
//   rustc --edition 2021 -O -C target-cpu=x86-64-v4 -C panic=abort --crate-type cdylib --target x86_64-pc-windows-gnu -C link-arg=-nostartfiles -C strip=symbols -o hlcy_rays.dll hlcy_rays.rs
// and put both into paper-server/src/main/resources/hlcy.
#![no_std]
use core::arch::x86_64::*;
use core::ffi::c_void;

#[panic_handler]
fn panic(_: &core::panic::PanicInfo) -> ! { loop {} }
#[no_mangle]
extern "C" fn rust_eh_personality() {} // core wants it for the linker, nothing here unwinds
// sorting uses memcpy: with its own one the Linux library needs nothing from outside
#[cfg(target_os = "linux")]
core::arch::global_asm!(".globl memcpy", ".hidden memcpy", "memcpy:", "mov rax, rdi", "mov rcx, rdx", "rep movsb", "ret");

const PADDED: usize = 1360;
const STEPS: usize = 24;
const CELLS: usize = 4096;
const AIR: f32 = 0.22500001;

/// the memory of HlcyRays.MEMORY
#[repr(C, align(64))]
struct Memory {
    step: [f64; PADDED * 3],
    power: [f32; PADDED],
    resistance: [f32; CELLS],
    hits: [u32; CELLS],
    first: [u32; CELLS],
    visited: [i32; CELLS],
}

type Env = *const *const [*const c_void; 235];

#[no_mangle]
pub unsafe extern "system" fn Java_org_bukkit_craftbukkit_HlcyRays_address(env: Env, _class: *const c_void, buffer: *const c_void) -> i64 {
    let get: extern "system" fn(Env, *const c_void) -> *const c_void = core::mem::transmute((**env)[230]); // GetDirectBufferAddress
    get(env, buffer) as i64
}

#[no_mangle]
#[target_feature(enable = "avx512f")]
pub unsafe extern "system" fn Java_org_bukkit_craftbukkit_HlcyRays_rays(_env: Env, _class: *const c_void, memory: i64, visit: i32, x: f64, y: f64, z: f64, ox: i32, oy: i32, oz: i32) -> i32 {
    let m = &mut *(memory as *mut Memory);
    if visit == 0 { rays::<false>(m, 0, x, y, z, ox, oy, oz) } else { rays::<true>(m, visit, x, y, z, ox, oy, oz) }
}

/// block coordinates of 16 positions, seen from the corner of the 16x16x16 blocks
#[inline]
#[target_feature(enable = "avx512f")]
unsafe fn cell(low: __m512d, high: __m512d, origin: __m512i) -> __m512i {
    const DOWN: i32 = _MM_FROUND_TO_NEG_INF | _MM_FROUND_NO_EXC;
    _mm512_sub_epi32(_mm512_inserti64x4::<1>(_mm512_castsi256_si512(_mm512_cvt_roundpd_epi32::<DOWN>(low)), _mm512_cvt_roundpd_epi32::<DOWN>(high)), origin)
}

#[inline]
#[target_feature(enable = "avx512f")]
unsafe fn rays<const VISIT: bool>(m: &mut Memory, visit: i32, x: f64, y: f64, z: f64, ox: i32, oy: i32, oz: i32) -> i32 {
    let (zero, air, visit) = (_mm512_setzero_ps(), _mm512_set1_ps(AIR), _mm512_set1_epi32(visit));
    let (ox, oy, oz) = (_mm512_set1_epi32(ox), _mm512_set1_epi32(oy), _mm512_set1_epi32(oz));
    let mut lanes = [0u32; 16];
    let mut count = 0usize;
    let mut g = 0usize;
    while g < PADDED {
        let step = |at: usize| _mm512_loadu_pd(m.step.as_ptr().add(at + g));
        let (sx0, sx1, sy0, sy1, sz0, sz1) = (step(0), step(8), step(PADDED), step(PADDED + 8), step(2 * PADDED), step(2 * PADDED + 8));
        let (mut x0, mut y0, mut z0) = (_mm512_set1_pd(x), _mm512_set1_pd(y), _mm512_set1_pd(z));
        let (mut x1, mut y1, mut z1) = (x0, y0, z0);
        let mut power = _mm512_loadu_ps(m.power.as_ptr().add(g));
        let mut alive = _mm512_cmp_ps_mask::<_CMP_GT_OQ>(power, zero);
        for s in 0..STEPS {
            let cells = _mm512_or_si512(cell(x0, x1, ox), _mm512_or_si512(_mm512_slli_epi32::<4>(cell(y0, y1, oy)), _mm512_slli_epi32::<8>(cell(z0, z1, oz))));
            let resistance = _mm512_mask_i32gather_ps::<4>(zero, alive, cells, m.resistance.as_ptr() as *const _);
            alive = _mm512_mask_cmp_ps_mask::<_CMP_GE_OQ>(alive, resistance, zero); // outside of the world the ray ends
            if VISIT { _mm512_mask_i32scatter_epi32::<4>(m.visited.as_mut_ptr() as *mut _, alive, cells, visit); }
            power = _mm512_mask_sub_ps(power, alive, power, resistance);
            let mut hit = (_mm512_mask_cmp_ps_mask::<_CMP_GT_OQ>(alive, power, zero) & _mm512_cmp_ps_mask::<_CMP_NEQ_OQ>(resistance, zero)) as u32;
            if hit != 0 {
                _mm512_storeu_si512(lanes.as_mut_ptr() as *mut _, cells);
                while hit != 0 {
                    let lane = hit.trailing_zeros() as usize;
                    hit &= hit - 1;
                    let c = *lanes.get_unchecked(lane) as usize & (CELLS - 1);
                    let first = m.first.get_unchecked_mut(c);
                    if *first == u32::MAX {
                        *m.hits.get_unchecked_mut(count & (CELLS - 1)) = c as u32;
                        count += 1;
                    }
                    *first = (*first).min(((g + lane) * 32 + s) as u32);
                }
            }
            power = _mm512_mask_sub_ps(power, alive, power, air);
            alive = _mm512_mask_cmp_ps_mask::<_CMP_GT_OQ>(alive, power, zero);
            if alive == 0 { break; }
            x0 = _mm512_add_pd(x0, sx0); x1 = _mm512_add_pd(x1, sx1);
            y0 = _mm512_add_pd(y0, sy0); y1 = _mm512_add_pd(y1, sy1);
            z0 = _mm512_add_pd(z0, sz0); z1 = _mm512_add_pd(z1, sz1);
        }
        g += 16;
    }
    // Java follows one ray after the other: sort by ray and step of the first hit
    let hits = core::slice::from_raw_parts_mut(m.hits.as_mut_ptr(), count);
    for c in hits.iter_mut() {
        let first = m.first.get_unchecked_mut(*c as usize & (CELLS - 1));
        *c |= *first << 12;
        *first = u32::MAX;
    }
    hits.sort_unstable();
    for c in hits.iter_mut() { *c &= CELLS as u32 - 1; }
    count as i32
}
