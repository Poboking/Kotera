//! 后处理参数的**线格式**（`PostFx::to_slice` / `from_slice`）：JNI 与桌面共用这一份编码，
//! 长度或顺序漂一位，画面会静默串味而不报错 —— 所以这里把长度、顺序、拒收口径都钉死。

use canvas::post::PostFx;

#[test]
fn slice_len_matches_documented_abi() {
    // 与 Kotlin `WgpuPostFx.FLOAT_COUNT` 同值；改这里必须双端同改。
    assert_eq!(PostFx::SLICE_LEN, 7);
    assert_eq!(PostFx::default().to_slice().len(), PostFx::SLICE_LEN);
}

#[test]
fn round_trip_preserves_every_field() {
    let fx = PostFx {
        bloom: 0.8,
        grade: 0.35,
        tint: [1.05, 0.95, 1.2],
        vignette: 0.4,
        threshold: 0.6,
    };
    let back = PostFx::from_slice(&fx.to_slice()).expect("合法参数不许被拒");
    assert_eq!(back.bloom, fx.bloom);
    assert_eq!(back.grade, fx.grade);
    assert_eq!(back.tint, fx.tint);
    assert_eq!(back.vignette, fx.vignette);
    assert_eq!(back.threshold, fx.threshold);
}

#[test]
fn default_is_off_and_any_effect_turns_it_on() {
    assert!(PostFx::default().is_off(), "缺省必须走原路径");
    let cases = [
        PostFx {
            bloom: 0.01,
            ..Default::default()
        },
        PostFx {
            grade: 0.01,
            ..Default::default()
        },
        PostFx {
            vignette: 0.01,
            ..Default::default()
        },
        PostFx {
            tint: [1.0, 1.0, 0.99],
            ..Default::default()
        },
    ];
    for fx in cases {
        assert!(!fx.is_off(), "任一项非缺省都必须切到后处理链：{fx:?}");
    }
}

#[test]
fn rejects_bad_length_nan_and_negative_intensity() {
    assert!(PostFx::from_slice(&[0.0; 6]).is_err(), "短一位必须拒收");
    assert!(PostFx::from_slice(&[0.0; 8]).is_err(), "长一位必须拒收");

    let mut inf = PostFx::default().to_slice();
    inf[0] = f32::INFINITY;
    assert!(PostFx::from_slice(&inf).is_err(), "Inf 会经 GPU 传播成整屏 NaN");

    let mut nan = PostFx::default().to_slice();
    nan[3] = f32::NAN;
    assert!(PostFx::from_slice(&nan).is_err(), "NaN 必须当场拒收");

    let mut neg = PostFx::default().to_slice();
    neg[5] = -0.2;
    assert!(PostFx::from_slice(&neg).is_err(), "负暗角强度必须拒收");
}

#[test]
fn threshold_is_clamped_into_unit_range() {
    let mut v = PostFx::default().to_slice();
    v[6] = 3.0;
    assert_eq!(PostFx::from_slice(&v).expect("超界阈值只夹不拒").threshold, 1.0);
    v[6] = -1.0;
    assert_eq!(PostFx::from_slice(&v).expect("超界阈值只夹不拒").threshold, 0.0);
}
