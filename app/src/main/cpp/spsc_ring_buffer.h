#pragma once

#include <atomic>
#include <cstddef>
#include <cstring>
#include <type_traits>

namespace whisperline {

/**
 * Lock-free Single-Producer Single-Consumer (SPSC) ring buffer.
 * Zero heap allocations, zero mutexes, safe for real-time Oboe audio callbacks.
 *
 * @tparam T Trivially copyable element type (e.g. int16_t).
 * @tparam CapacityPow2 Capacity in elements; MUST be a power of two.
 */
template <typename T, size_t CapacityPow2>
class SpscRingBuffer {
    static_assert((CapacityPow2 & (CapacityPow2 - 1)) == 0, "CapacityPow2 must be a power of two");
    static_assert(std::is_trivially_copyable<T>::value, "T must be trivially copyable");

public:
    SpscRingBuffer() noexcept = default;

    void reset() noexcept {
        readIndex_.store(0, std::memory_order_relaxed);
        writeIndex_.store(0, std::memory_order_relaxed);
    }

    size_t availableRead() const noexcept {
        const size_t w = writeIndex_.load(std::memory_order_acquire);
        const size_t r = readIndex_.load(std::memory_order_relaxed);
        return w - r;
    }

    size_t availableWrite() const noexcept {
        const size_t w = writeIndex_.load(std::memory_order_relaxed);
        const size_t r = readIndex_.load(std::memory_order_acquire);
        return CapacityPow2 - (w - r);
    }

    /**
     * Writes up to [count] items from [src]. Returns actual number of items written.
     * Safe to call from producer thread only.
     */
    size_t write(const T* src, size_t count) noexcept {
        if (count == 0) return 0;
        const size_t w = writeIndex_.load(std::memory_order_relaxed);
        const size_t r = readIndex_.load(std::memory_order_acquire);
        const size_t freeSpace = CapacityPow2 - (w - r);
        const size_t toWrite = count < freeSpace ? count : freeSpace;
        if (toWrite == 0) return 0;

        const size_t mask = CapacityPow2 - 1;
        const size_t start = w & mask;
        const size_t firstPart = (CapacityPow2 - start) < toWrite ? (CapacityPow2 - start) : toWrite;
        std::memcpy(&buffer_[start], src, firstPart * sizeof(T));
        const size_t secondPart = toWrite - firstPart;
        if (secondPart > 0) {
            std::memcpy(&buffer_[0], src + firstPart, secondPart * sizeof(T));
        }

        writeIndex_.store(w + toWrite, std::memory_order_release);
        return toWrite;
    }

    /**
     * Reads up to [count] items into [dst]. Returns actual number of items read.
     * Safe to call from consumer thread only.
     */
    size_t read(T* dst, size_t count) noexcept {
        if (count == 0) return 0;
        const size_t r = readIndex_.load(std::memory_order_relaxed);
        const size_t w = writeIndex_.load(std::memory_order_acquire);
        const size_t avail = w - r;
        const size_t toRead = count < avail ? count : avail;
        if (toRead == 0) return 0;

        const size_t mask = CapacityPow2 - 1;
        const size_t start = r & mask;
        const size_t firstPart = (CapacityPow2 - start) < toRead ? (CapacityPow2 - start) : toRead;
        std::memcpy(dst, &buffer_[start], firstPart * sizeof(T));
        const size_t secondPart = toRead - firstPart;
        if (secondPart > 0) {
            std::memcpy(dst + firstPart, &buffer_[0], secondPart * sizeof(T));
        }

        readIndex_.store(r + toRead, std::memory_order_release);
        return toRead;
    }

    /**
     * Drops up to [count] items from the consumer side. Returns number dropped.
     */
    size_t discard(size_t count) noexcept {
        const size_t r = readIndex_.load(std::memory_order_relaxed);
        const size_t w = writeIndex_.load(std::memory_order_acquire);
        const size_t avail = w - r;
        const size_t toDrop = count < avail ? count : avail;
        readIndex_.store(r + toDrop, std::memory_order_release);
        return toDrop;
    }

private:
    alignas(64) std::atomic<size_t> writeIndex_{0};
    alignas(64) std::atomic<size_t> readIndex_{0};
    alignas(64) T buffer_[CapacityPow2]{};
};

} // namespace whisperline
