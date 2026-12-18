//! 调用边界错误。
#![forbid(unsafe_code)]

use eratw_vm_types::ErbError;

#[derive(Debug, Clone, PartialEq)]
pub enum CallError {
    NoSuchFunction(String),
    NotInCall,
    /// 正在执行中再次 call_function（M0 没有 await 挂起点）。
    InCall,
    Erb(ErbError),
}

impl CallError {
    pub fn erb(&self) -> Option<&ErbError> {
        match self {
            CallError::Erb(e) => Some(e),
            _ => None,
        }
    }
}

impl std::fmt::Display for CallError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            CallError::NoSuchFunction(n) => write!(f, "no such function: {n}"),
            CallError::NotInCall => write!(f, "not in call"),
            CallError::InCall => write!(f, "already in call"),
            CallError::Erb(e) => write!(f, "{}", e.display_text()),
        }
    }
}

impl std::error::Error for CallError {}
