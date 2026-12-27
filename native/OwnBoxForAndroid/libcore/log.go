package libcore

// neko_log（libneko）的自实现替代：
// 带缓冲与内存字节计数阈值截断的文件日志 writer，同时接管标准库 log 的输出。
// 避免每行日志都触发 fstat() 与无缓冲 write() 系统调用；仅在缓冲区有脏数据时挂一次
// 延迟刷盘定时器，空载零唤醒。

import (
	"bufio"
	"log"
	"os"
	"sync"
	"time"
)

const (
	logBufferSize   = 16 * 1024
	logFlushDelay   = time.Second
	logFlushBytes   = 8 * 1024
)

type fileLogWriter struct {
	access       sync.Mutex
	file         *os.File
	buf          *bufio.Writer
	path         string
	maxSize      int64
	writtenBytes int64
	dirty        bool
	flushTimer   *time.Timer
	disabled     bool
}

var platformLog = new(fileLogWriter)

// setupLog 初始化日志文件；truncateOnStart 时在原 inode 上清空旧日志。
// Android 的主进程和 :bg 进程会同时持有 neko.log。不能先 Remove 再 Open，
// 否则较早启动的进程仍会写入已取消链接的旧 inode，导出时只能看到后启动进程的日志。
func setupLog(maxSizeBytes int, path string, truncateOnStart bool, disabled bool) {
	platformLog.access.Lock()
	defer platformLog.access.Unlock()

	platformLog.flushLocked()
	if platformLog.flushTimer != nil {
		platformLog.flushTimer.Stop()
		platformLog.flushTimer = nil
	}

	platformLog.maxSize = int64(maxSizeBytes)
	platformLog.path = path
	platformLog.disabled = disabled

	flags := os.O_CREATE | os.O_APPEND | os.O_WRONLY
	if truncateOnStart {
		flags |= os.O_TRUNC
	}
	file, err := os.OpenFile(path, flags, 0644)
	if err != nil {
		log.Println("open log file failed:", err)
		return
	}
	platformLog.file = file
	platformLog.buf = bufio.NewWriterSize(file, logBufferSize)
	platformLog.writtenBytes = 0
	if !truncateOnStart {
		if info, statErr := file.Stat(); statErr == nil {
			platformLog.writtenBytes = info.Size()
		}
	}

	// 标准库 log 也写入同一文件
	log.SetOutput(platformLog)
	log.SetFlags(log.LstdFlags | log.LUTC)
}

func (w *fileLogWriter) scheduleFlushLocked() {
	if w.flushTimer != nil {
		return
	}
	w.flushTimer = time.AfterFunc(logFlushDelay, func() {
		w.access.Lock()
		defer w.access.Unlock()
		w.flushTimer = nil
		w.flushLocked()
	})
}

func (w *fileLogWriter) flushLocked() {
	if !w.dirty || w.buf == nil {
		return
	}
	_ = w.buf.Flush()
	w.dirty = false
}

func (w *fileLogWriter) Write(p []byte) (n int, err error) {
	w.access.Lock()
	defer w.access.Unlock()
	if w.disabled || w.file == nil {
		return len(p), nil
	}
	if w.buf == nil {
		w.buf = bufio.NewWriterSize(w.file, logBufferSize)
	}
	// 仅在内存计数达到上限阈值时才 Flush 并执行一次真实 Stat/截断，消除逐行 fstat syscall。
	if w.maxSize > 0 && w.writtenBytes+int64(len(p)) > w.maxSize {
		w.flushLocked()
		if info, statErr := w.file.Stat(); statErr == nil {
			if info.Size()+int64(len(p)) > w.maxSize {
				_ = w.file.Truncate(0)
				_, _ = w.file.Seek(0, 0)
				w.writtenBytes = 0
			} else {
				w.writtenBytes = info.Size()
			}
		} else {
			_ = w.file.Truncate(0)
			_, _ = w.file.Seek(0, 0)
			w.writtenBytes = 0
		}
	}
	n, err = w.buf.Write(p)
	w.writtenBytes += int64(n)
	if n > 0 {
		w.dirty = true
		if w.buf.Buffered() >= logFlushBytes {
			w.flushLocked()
		} else {
			w.scheduleFlushLocked()
		}
	}
	return n, err
}

// Flush 将缓冲区日志立即刷盘（在 Sleep/Close 前调用）。
func (w *fileLogWriter) Flush() {
	w.access.Lock()
	defer w.access.Unlock()
	if w.flushTimer != nil {
		w.flushTimer.Stop()
		w.flushTimer = nil
	}
	w.flushLocked()
}

// Truncate 清空日志文件（对应原 neko_log.LogWriter.Truncate，供 NekoLogClear 调用）。
func (w *fileLogWriter) Truncate() {
	w.access.Lock()
	defer w.access.Unlock()
	if w.flushTimer != nil {
		w.flushTimer.Stop()
		w.flushTimer = nil
	}
	if w.file == nil {
		return
	}
	if w.buf != nil {
		w.buf.Reset(w.file)
	}
	w.dirty = false
	_ = w.file.Truncate(0)
	_, _ = w.file.Seek(0, 0)
	w.writtenBytes = 0
}
