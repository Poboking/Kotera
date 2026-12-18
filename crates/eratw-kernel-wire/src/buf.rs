//! 固定页大小的分页输出缓冲 [`PageBuf`]。
//!
//! 用途：`eratw-kernel-ffi` 在构造回复/事件批（大控制台 delta 等）时可以按页追加，
//! 不需要为一条超长回复预留一大块连续 `Vec`；最后按页拷贝到 C ABI 的
//! `EratwByteBuf`（`ptr/len/cap` 连续内存）。本类型只做字节存储，不含任何业务语义。

use crate::codec::WireOut;

/// 固定页大小的字节缓冲：追加只写最后一页，页满后新开一页。
///
/// 所有页（除最后一页）长度恒等于 `page_size`；总字节数由 [`PageBuf::len`] 给出，
/// 与分发无关。
#[derive(Debug, Clone)]
pub struct PageBuf {
    page_size: usize,
    pages: Vec<Vec<u8>>,
    len: usize,
}

impl PageBuf {
    /// 默认页大小 64 KiB。
    pub const DEFAULT_PAGE_SIZE: usize = 64 * 1024;

    /// 新建空分页缓冲；`page_size == 0` 按 1 处理（避免除零/零容量死循环）。
    pub fn new(page_size: usize) -> Self {
        Self {
            page_size: page_size.max(1),
            pages: Vec::new(),
            len: 0,
        }
    }

    /// 新建空分页缓冲（[`PageBuf::DEFAULT_PAGE_SIZE`]）。
    pub fn with_default_page_size() -> Self {
        Self::new(Self::DEFAULT_PAGE_SIZE)
    }

    /// 页大小（字节）。
    pub fn page_size(&self) -> usize {
        self.page_size
    }

    /// 已写入总字节数。
    pub fn len(&self) -> usize {
        self.len
    }

    /// 是否为空。
    pub fn is_empty(&self) -> bool {
        self.len == 0
    }

    /// 已分配的页数（`len == 0` 时为 0）。
    pub fn page_count(&self) -> usize {
        self.pages.len()
    }

    /// 第 `index` 页的字节切片；越界返回 `None`。
    pub fn page(&self, index: usize) -> Option<&[u8]> {
        self.pages.get(index).map(|p| p.as_slice())
    }

    /// 按写入顺序迭代各页。
    pub fn pages(&self) -> impl Iterator<Item = &[u8]> {
        self.pages.iter().map(|p| p.as_slice())
    }

    /// 追加一段字节（跨页自动切分）。
    pub fn extend_from_slice(&mut self, mut bytes: &[u8]) {
        while !bytes.is_empty() {
            let need_new_page = match self.pages.last() {
                Some(page) => page.len() == self.page_size,
                None => true,
            };
            if need_new_page {
                self.pages.push(Vec::with_capacity(self.page_size));
            }
            let page = self.pages.last_mut().expect("page just ensured");
            let room = self.page_size - page.len();
            let take = room.min(bytes.len());
            page.extend_from_slice(&bytes[..take]);
            self.len += take;
            bytes = &bytes[take..];
        }
    }

    /// 追加单个字节。
    pub fn push(&mut self, byte: u8) {
        self.extend_from_slice(&[byte]);
    }

    /// 清空（保留已分配页容量以便复用）。
    pub fn clear(&mut self) {
        for page in &mut self.pages {
            page.clear();
        }
        self.pages.clear();
        self.len = 0;
    }

    /// 把全部页按顺序拷贝成一个连续 `Vec<u8>`（`EratwByteBuf` 的连续内存形态）。
    pub fn copy_to_vec(&self) -> Vec<u8> {
        let mut out = Vec::with_capacity(self.len);
        for page in &self.pages {
            out.extend_from_slice(page);
        }
        out
    }

    /// 从某偏移起拷贝 `len` 字节（用于对分页缓冲做字典序/前缀比对等只读访问）。
    ///
    /// 偏移/长度越界时返回已能拷贝的部分（不 panic）。
    pub fn copy_range(&self, offset: usize, len: usize) -> Vec<u8> {
        let mut out = Vec::with_capacity(len.min(self.len.saturating_sub(offset)));
        if offset >= self.len || len == 0 {
            return out;
        }
        let mut remaining = len.min(self.len - offset);
        let mut skip = offset;
        for page in &self.pages {
            if remaining == 0 {
                break;
            }
            if skip >= page.len() {
                skip -= page.len();
                continue;
            }
            let start = skip;
            skip = 0;
            let take = (page.len() - start).min(remaining);
            out.extend_from_slice(&page[start..start + take]);
            remaining -= take;
        }
        out
    }
}

impl Default for PageBuf {
    fn default() -> Self {
        Self::with_default_page_size()
    }
}

impl WireOut for PageBuf {
    fn put_bytes(&mut self, bytes: &[u8]) {
        self.extend_from_slice(bytes);
    }
}

impl From<PageBuf> for Vec<u8> {
    fn from(buf: PageBuf) -> Vec<u8> {
        buf.copy_to_vec()
    }
}
