#include <assert.h>
#include <stdint.h>
#include <stdio.h>
#include "shared_layout.h"

int main(void) {
    const uint64_t cap = VSTPOC_AUDIO_RING_FRAMES, block = 512;
    assert(vstpoc_ring_has_space(0, 0, block));
    assert(vstpoc_ring_has_space(cap-block, 0, block));
    assert(!vstpoc_ring_has_space(cap-block+1, 0, block));
    assert(!vstpoc_ring_has_space(cap, 0, block));
    assert(!vstpoc_ring_has_space(cap+1, 0, block));
    assert(vstpoc_ring_has_space(cap, block, block));
    assert(vstpoc_ring_has_space(255, UINT64_MAX-256, block));
    // Model a stalled consumer and recovery: no partial block or input advance
    // on backpressure, and sequential publication after space is freed.
    uint64_t head = cap, tail = 0, input = 0;
    for (unsigned i = 0; i < 100; ++i) {
        if (vstpoc_ring_has_space(head, tail, block)) {
            head += block; input += block;
        }
    }
    assert(head == cap && input == 0);
    for (unsigned i = 0; i < 100; ++i) {
        tail += block;
        assert(vstpoc_ring_has_space(head, tail, block));
        head += block; input += block;
        assert(head-tail == cap);
    }
    assert(input == 100*block);
    puts("Guest complete-block backpressure policy: PASS");
    return 0;
}
