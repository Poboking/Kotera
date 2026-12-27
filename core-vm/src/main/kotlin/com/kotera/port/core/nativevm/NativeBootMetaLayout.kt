package com.kotera.port.core.nativevm

/**
 * 原生 `program.meta` 解析结果的槽位 / 节点标签 / 位域布局（与 `crates/vm-native/src/jni.rs`、
 * `meta.rs` 一一对应；改任何一侧必须同改另一侧）。
 */

// ---- 数组束槽位（Object[43]） ----
internal const val META_SLOT_STRINGS = 0
internal const val META_SLOT_HEADER = 1
internal const val META_SLOT_LABEL_SET_KEYS = 2
internal const val META_SLOT_LABEL_SET_OFF = 3
internal const val META_SLOT_LABEL_NAMES = 4
internal const val META_SLOT_LABEL_PCS = 5
internal const val META_SLOT_FILE_KEYS = 6
internal const val META_SLOT_FILE_VALUES = 7
internal const val META_SLOT_DATASEC_IDX = 8
internal const val META_SLOT_DATASEC_GROUP_OFF = 9
internal const val META_SLOT_GROUP_EXPR_OFF = 10
internal const val META_SLOT_GROUP_EXPR_IDS = 11
internal const val META_SLOT_NODE_TAG = 12
internal const val META_SLOT_NODE_LINE = 13
internal const val META_SLOT_NODE_COL = 14
internal const val META_SLOT_NODE_IVAL = 15
internal const val META_SLOT_NODE_STR1 = 16
internal const val META_SLOT_NODE_STR2 = 17
internal const val META_SLOT_NODE_AUX = 18
internal const val META_SLOT_NODE_CHILD_OFF = 19
internal const val META_SLOT_NODE_CHILD_CNT = 20
internal const val META_SLOT_CHILDREN = 21
internal const val META_SLOT_FUNCTIONS = 22
internal const val META_SLOT_GLOBAL_DIMS = 23
internal const val META_SLOT_PRIVATE_DIMS = 24
internal const val META_SLOT_PRIVATE_DIMS_DIMS = 25
internal const val META_SLOT_PRIVATE_DEF_INTS = 26
internal const val META_SLOT_PRIVATE_DEF_STR_IDS = 27
internal const val META_SLOT_PRIVATE_DEF_FLOAT_BITS = 28
internal const val META_SLOT_MACRO_KEYS = 29
internal const val META_SLOT_MACRO_VALUES = 30
internal const val META_SLOT_CONST_KEYS = 31
internal const val META_SLOT_CONST_VALUES = 32
internal const val META_SLOT_STR_CONST_KEYS = 33
internal const val META_SLOT_STR_CONST_VALUES = 34
internal const val META_SLOT_LOAD_WARN_FILE = 35
internal const val META_SLOT_LOAD_WARN_LINE = 36
internal const val META_SLOT_LOAD_WARN_MSG = 37
internal const val META_SLOT_PARAM_KEYS = 38
internal const val META_SLOT_PARAM_ARG_OFF = 39
internal const val META_SLOT_PARAM_ARG_NODES = 40
internal const val META_SLOT_METHOD_KEYS = 41
internal const val META_SLOT_METHOD_CODES = 42
internal const val META_SLOT_COUNT = 43

// ---- header 下标 ----
internal const val META_HEAD_ENGINE = 0
internal const val META_HEAD_SHA = 1
internal const val META_HEAD_SYS_SAVE = 2
internal const val META_HEAD_WARN_PRESENT = 3

// ---- 表达式节点标签（与 meta.rs 一致） ----
internal const val META_NODE_INT = 0
internal const val META_NODE_FLOAT = 1
internal const val META_NODE_STR = 2
internal const val META_NODE_NULL = 3
internal const val META_NODE_VAR = 4
internal const val META_NODE_KIDX = 5
internal const val META_NODE_CALL = 6
internal const val META_NODE_UNARY = 7
internal const val META_NODE_UNARYA = 8
internal const val META_NODE_BINARY = 9
internal const val META_NODE_TERN = 10
internal const val META_NODE_FORM = 11
internal const val META_NODE_PART_TEXT = 12
internal const val META_NODE_PART_EMB = 13
internal const val META_NODE_CONV_CURLY = 14
internal const val META_NODE_CONV_PERCENT = 15
internal const val META_NODE_CONV_YENAT = 16

// ---- 节点 aux 位域 ----
internal const val META_TYPE_MASK = 3
internal const val META_TYPE_STR = 1
internal const val META_VAR_NOARG = 4
internal const val META_VAR_CONST = 8
internal const val META_BINARY_OP_SHIFT = 2

// ---- 固定步长 ----
internal const val META_FUNC_STRIDE = 12
internal const val META_GLOBAL_DIM_STRIDE = 3
internal const val META_PRIVATE_DIM_STRIDE = 12

// ---- function 段字段下标（每条 stride 12） ----
internal const val META_FUNC_F_INDEX = 0
internal const val META_FUNC_F_DEF_INDEX = 1
internal const val META_FUNC_F_KEY = 2
internal const val META_FUNC_F_NAME = 3
internal const val META_FUNC_F_FLAGS = 4
internal const val META_FUNC_F_ARG_INT = 5
internal const val META_FUNC_F_ARG_STR = 6
internal const val META_FUNC_F_LOCAL_SIZE = 7
internal const val META_FUNC_F_LOCALS_SIZE = 8
internal const val META_FUNC_F_FLOAT_LOCAL_SIZE = 9
internal const val META_FUNC_F_RETURNS_FLOAT = 10
internal const val META_FUNC_F_POSITION = 11

// ---- global-dim 段字段下标（每条 stride 3） ----
internal const val META_GDIM_F_FILE = 0
internal const val META_GDIM_F_LINE = 1
internal const val META_GDIM_F_RAW = 2

// ---- function flags 位 ----
internal const val META_FUNC_FLAG_EVENT = 1
internal const val META_FUNC_FLAG_METHOD = 2
internal const val META_FUNC_FLAG_ONLY = 4
internal const val META_FUNC_FLAG_PRI = 8
internal const val META_FUNC_FLAG_LATER = 16
internal const val META_FUNC_FLAG_SINGLE = 32
internal const val META_FUNC_FLAG_RETURNS_STR = 64

// ---- private-dim 标志位 ----
internal const val META_PRIV_FLAG_STR = 1
internal const val META_PRIV_FLAG_CONST = 2
internal const val META_PRIV_FLAG_REF = 4
internal const val META_PRIV_FLAG_GLOBAL = 8
internal const val META_PRIV_FLAG_SAVEDATA = 16
internal const val META_PRIV_FLAG_CHARA = 32
internal const val META_PRIV_FLAG_STATIC = 64
internal const val META_PRIV_FLAG_PRIVATE = 128
internal const val META_PRIV_FLAG_FLOAT = 256

// ---- private-dim 段字段下标（每条 stride 12） ----
internal const val META_PRIV_F_FUNC_KEY = 0
internal const val META_PRIV_F_NAME = 1
internal const val META_PRIV_F_FLAGS = 2
internal const val META_PRIV_F_DIMS_OFF = 3
internal const val META_PRIV_F_DIMS_LEN = 4
internal const val META_PRIV_F_DEF_INT_KIND = 5
internal const val META_PRIV_F_DEF_INT_OFF = 6
internal const val META_PRIV_F_DEF_INT_LEN = 7
internal const val META_PRIV_F_DEF_STR_KIND = 8
internal const val META_PRIV_F_DEF_STR_OFF = 9
internal const val META_PRIV_F_DEF_STR_LEN = 10
internal const val META_PRIV_F_DEF_FLOAT_KIND = 11

// ---- private-dim 默认值种类 ----
internal const val META_DEF_NULL = 0
internal const val META_DEF_EMPTY = 1
internal const val META_DEF_PRESENT = 2

// ---- method-type 码 ----
internal const val META_METHOD_INT = 0
internal const val META_METHOD_STR = 1
internal const val META_METHOD_UNKNOWN = 2
