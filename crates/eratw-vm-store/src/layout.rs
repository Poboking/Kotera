//! 变量定义、存储分族与系统布局（4.981 移植口径）。
//!
//! 锚：`poc/poc-varstore.md`（V1/V5/V8）、`recon/core-vars-entity.md`
//! · `VariableSizes.kt` 默认尺寸（int1D 65×1000、str1D 7×100、int2D 6×[100,100]、
//!   int3D 2×[100,100,100]、charaInt1D 84×100、charaStr1D 1×100、charaInt2D [1,1]）
//! · 覆盖项：FLAG=10000、ITEMPRICE=maxDataList[6]=1000、RANDDATA=625、STR=maxDataList[10]=20000、
//!   TALENT/CFLAG=1000、JUEL/GOTJUEL=200
//! · `VariableSizes.kt:390-410` CDFLAG 告警口径 vs `ConstantData.cs:642-668` CodeEE。

/// `VariableSizes.maxDataList`（29 项），供 CSV 列尺寸与 CDFLAG/ITEMPRICE/STR 派生。
pub const MAX_DATA: [u32; 29] = [
    100, 100, 1000, 200, 1000, 100, 1000, 100, 1000, 100, 20000, 100, 100, 10000, 1000, 1000, 100,
    100, 1000, 1, 1, 20000, 100, 100, 1000, 100, 100, 100, 100,
];

/// 稀疏覆盖层容量上限（`recon/core-vars-entity.md`: cap 65536）。
pub const SPARSE_LIMIT: usize = 1 << 16;

/// 存储分族。tag 值用于 SKey.family（family 修正：防跨族同 array/pos/elem 碰撞）。
#[derive(Clone, Copy, PartialEq, Eq, Debug, Hash)]
pub enum Storage {
    GInt1,
    GInt2,
    GInt3,
    GStr1,
    CInt1,
    CInt2,
    CStr1,
    Csv,
    Ref,
    Forbid,
    /// 4.981 `#DIMF` 一维浮点数组（`TypeIsFloat` 用户变量）。
    Float1,
    /// 0 维浮点标量（`FloatScalarVariableToken` / `FloatScalar`）。
    Float0,
    /// `#DIMF` 2D/3D 与角色浮点：C# 4.981 装载拒载（`VariableData.cs:469-474,553-559,585-591`）；
    /// 保留独立存储族供 Rust 侧形状/预算完备性与反例测试，不伪造 Kotlin 可达声明。
    Float2,
    Float3,
    CFloat1,
    CFloat2,
    CFloat3,
    /// `LOCALF`/`ARGF` 一维局部浮点（`LocalFloat1DVariableToken`，按函数持久）。
    LocalFloat,
    /// 动态作用域浮点（`DynamicFloatUserVar`，进入作用域才分配）。
    DynamicFloat,
}

impl Storage {
    pub fn tag(self) -> u16 {
        match self {
            Storage::GInt1 => 1,
            Storage::GInt2 => 2,
            Storage::GInt3 => 3,
            Storage::GStr1 => 4,
            Storage::CInt1 => 5,
            Storage::CInt2 => 6,
            Storage::CStr1 => 7,
            Storage::Csv => 8,
            Storage::Ref => 10,
            Storage::Forbid => 9,
            Storage::Float1 => 11,
            Storage::Float0 => 12,
            Storage::Float2 => 13,
            Storage::Float3 => 14,
            Storage::CFloat1 => 15,
            Storage::CFloat2 => 16,
            Storage::CFloat3 => 17,
            Storage::LocalFloat => 18,
            Storage::DynamicFloat => 19,
        }
    }

    pub fn is_chara(self) -> bool {
        matches!(
            self,
            Storage::CInt1
                | Storage::CInt2
                | Storage::CStr1
                | Storage::CFloat1
                | Storage::CFloat2
                | Storage::CFloat3
        )
    }

    pub fn is_str(self) -> bool {
        matches!(self, Storage::GStr1 | Storage::CStr1 | Storage::Csv)
    }
}

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum VarType {
    Int,
    Str,
    Ref,
    /// 4.981 `TypeIsFloat`（`UserDefinedVariable.cs:14`、`VariableToken.IsFloat`）。
    Float,
}

/// 变量定义（蓝图 §2.2.3 `VarDef` 的 store 侧形态）。
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct VarDef {
    /// 规范名（大写；名字归一化由注册表负责，store 只按此名索引）。
    pub name: String,
    pub storage: Storage,
    /// 同族列序号。
    pub index: u16,
    pub dims: [u32; 3],
    pub rank: u8,
    pub typ: VarType,
    pub is_forbid: bool,
    pub writable: bool,
    /// 用户 `#DIM GLOBAL` 标记。`reset_local_values` 跳过全局用户变量；
    /// `reset_global_float_values` 只复位这一组（`VariableStore.kt:4428-4456`，
    /// spec `VariableData.cs:3347-3375`）。系统定义与普通测试定义缺省 false。
    pub is_global: bool,
    /// 私有变量所属函数键（大写）。`None` = 全局/系统/内建。
    ///
    /// 对应 Kotlin `privateVars[funcKey]` 的归属：`enterFunction` 对本函数私有动态变量
    /// 逐个 `scopeIn()`、`leaveFunction` 逐个 `scopeOut()`（`VariableStore.kt:3339-3344,
    /// 3379`）。store 层只对 `Storage::DynamicFloat` 消费此字段（其它族的动态变量不在本 crate）。
    pub private_of: Option<String>,
    /// 由 `#DIM/#DIMF/#DIMS` 声明的用户变量（Kotlin `UserVar` 分支）vs 系统/内建定义
    /// （Kotlin `VarDef` 分支）。错类型读写文案两路不同（见 `StoreFault` Display）：
    /// 用户整/串变量的跨型通道走 `UserVar` 基类（`UserVariables.kt:1884-1899`），
    /// 系统定义走 `wrongTypeError`（`VariableStore.kt:1141-1148`）；浮点两路同文。
    pub is_user: bool,
    /// 单行（非角色变量一行；角色变量每角色一行）元素数 = dims 乘积（rank0 = 1）。
    pub row_len: u64,
}

impl VarDef {
    pub fn is_chara(&self) -> bool {
        self.storage.is_chara()
    }

    /// 下标参数个数 = rank + (角色变量 ? 1 : 0)。
    pub fn arg_count(&self) -> usize {
        self.rank as usize + usize::from(self.is_chara())
    }

    /// 合法线性长度（rank0 = 1；角色变量不含角色行乘数）。
    pub fn elem_count(&self) -> u64 {
        self.row_len
    }
}

/// 构造一个定义；dims 按 rank 截取。内部乘积用 u64 checked（POC i64 checked 的延续）。
pub fn make_def(
    name: impl Into<String>,
    storage: Storage,
    index: u16,
    dims: &[u32],
    writable: bool,
) -> VarDef {
    let mut d = [0u32; 3];
    for (i, &v) in dims.iter().enumerate().take(3) {
        d[i] = v;
    }
    let rank = dims.len().min(3) as u8;
    let mut row_len: u64 = 1;
    for &v in dims.iter().take(3) {
        row_len = row_len.saturating_mul(v as u64);
    }
    let typ = match storage {
        Storage::Ref => VarType::Ref,
        s if s.is_str() => VarType::Str,
        Storage::Float1
        | Storage::Float0
        | Storage::Float2
        | Storage::Float3
        | Storage::CFloat1
        | Storage::CFloat2
        | Storage::CFloat3
        | Storage::LocalFloat
        | Storage::DynamicFloat => VarType::Float,
        _ => VarType::Int,
    };
    VarDef {
        name: name.into(),
        storage,
        index,
        dims: d,
        rank,
        typ,
        is_forbid: storage == Storage::Forbid,
        writable,
        is_global: false,
        private_of: None,
        is_user: false,
        row_len,
    }
}

/// 4.981 系统布局：65 int1D、7 str1D、6 int2D、2 int3D、84 chara int1D、1 chara str1D、
/// 1 chara int2D、29 CSV、1 IsForbid。全部列为 0 初始化；CSV 列为空串（C# 官方初值
/// `names[slot] = new string[MaxDataList[slot]]`，`ConstantData.cs:676-680`）。
pub fn system_defs() -> Vec<VarDef> {
    let mut defs: Vec<VarDef> = Vec::new();
    let mut int1d = [1000u32; 65];
    int1d[3] = 10000; // FLAG
    int1d[60] = MAX_DATA[6]; // ITEMPRICE
    int1d[64] = 625; // RANDDATA
    let mut str1d = [100u32; 7];
    str1d[1] = MAX_DATA[10]; // STR
    let mut cint1d = [100u32; 84];
    cint1d[3] = 1000; // TALENT
    cint1d[9] = 1000; // CFLAG
    cint1d[10] = 200; // JUEL
    cint1d[15] = 200; // GOTJUEL

    for k in 0..65 {
        // k=60 是 ITEMPRICE：`VariableCode.ITEMPRICE = 0x3C | __INTEGER__ | __ARRAY_1D__ | __UNCHANGEABLE__`，
        // 官方以 `Int1DConstantToken` 构造（1.824 VariableData.cs:3111 / 4.981 VariableData.cs:281），
        // 写路径抛 `AssignToConst`（1.824 VariableToken.cs:157-200 的 ConstantToken 子类覆盖）。
        let writable = k != 60;
        defs.push(make_def(format!("INT1_{k}"), Storage::GInt1, k, &[int1d[k as usize]], writable));
    }
    for k in 0..7 {
        defs.push(make_def(format!("STR1_{k}"), Storage::GStr1, k, &[str1d[k as usize]], true));
    }
    for k in 0..6 {
        defs.push(make_def(format!("INT2_{k}"), Storage::GInt2, k, &[100, 100], true));
    }
    for k in 0..2 {
        defs.push(make_def(format!("INT3_{k}"), Storage::GInt3, k, &[100, 100, 100], true));
    }
    for k in 0..84 {
        defs.push(make_def(format!("CINT1_{k}"), Storage::CInt1, k, &[cint1d[k as usize]], true));
    }
    defs.push(make_def("CSTR1_0", Storage::CStr1, 0, &[100], true));
    defs.push(make_def("CINT2_0", Storage::CInt2, 0, &[1, 1], true)); // CDFLAG
    for k in 0..29 {
        defs.push(make_def(format!("CSV_{k}"), Storage::Csv, k as u16, &[MAX_DATA[k]], false));
    }
    defs.push(make_def("FORBID_VAR", Storage::Forbid, 0, &[], false));
    defs
}

/// 4.981 移植口径的 CDFLAG 尺寸裁决（`VariableSizes.kt:390-410`）。
/// `legacy_csharp = true` 复刻 1.824 C# 的 CodeEE 抛错口径（`ConstantData.cs:642-668`）。
pub fn decide_cdflag(
    main_changed: bool,
    names_changed: bool,
    dims_main: (usize, usize),
    names: (usize, usize),
    legacy_csharp: bool,
    warnings: &mut Vec<String>,
) -> Result<(usize, usize), String> {
    let (width, height) = dims_main;
    if main_changed && names_changed {
        if width != names.0 || height != names.1 {
            if legacy_csharp {
                return Err("CDFLAG size conflicts CDFLAGNAME1/2 -> CodeEE".to_string());
            }
            warnings.push(format!(
                "VariableSize.csv: CDFLAG 的 2 维尺寸（{} x {}）与 CDFLAGNAME1/2（{} x {}）不一致；C# 在此抛 CodeEE，本移植告警后保留 CDFLAG 侧",
                width, height, names.0, names.1
            ));
        }
    } else if names_changed {
        if (names.0 as u64) * (names.1 as u64) > 1_000_000 {
            warnings.push(format!(
                "VariableSize.csv: CDFLAG 元素数超过 1000000（{} x {}）",
                names.0, names.1
            ));
        } else {
            return Ok(names);
        }
    }
    Ok(dims_main)
}
