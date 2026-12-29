package com.reportstudio.ask;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AskEngineCanaryTest {
    @Test
    void bucketIsStableForSameConversation() {
        int bucket = AskEngineCanary.bucket("conversation-abc");
        for (int i = 0; i < 10; i++) {
            assertEquals(bucket, AskEngineCanary.bucket("conversation-abc"));
        }
        assertTrue(bucket >= 0 && bucket < 100);
    }

    @Test
    void bucketSpreadsAcrossRangeAndBothSidesOfHalf() {
        Set<Integer> buckets = new HashSet<>();
        int below = 0;
        int above = 0;
        for (int i = 0; i < 2000; i++) {
            int bucket = AskEngineCanary.bucket("c-" + i);
            buckets.add(bucket);
            if (bucket < 50) {
                below++;
            } else {
                above++;
            }
        }
        assertEquals(100, buckets.size());
        assertTrue(below > 700 && above > 700);
    }

    @Test
    void percentZeroNeverEntersAndPercentHundredAlwaysEnters() {
        for (int i = 0; i < 200; i++) {
            String id = "c-zero-" + i;
            assertFalse(AskEngineCanary.inCanary(id, List.of(), 0));
            assertTrue(AskEngineCanary.inCanary(id, List.of("history"), 100));
            assertTrue(AskEngineCanary.inCanary(id, List.of(), 100));
        }
        assertFalse(AskEngineCanary.inCanary(null, List.of(), 50));
        assertFalse(AskEngineCanary.inCanary(" ", List.of(), 50));
    }

    @Test
    void partialCanaryOnlyIncludesNewConversationsWithBucketInsidePercent() {
        String inside = null;
        String outside = null;
        for (int i = 0; i < 10_000 && (inside == null || outside == null); i++) {
            String id = "c-new-" + i;
            int bucket = AskEngineCanary.bucket(id);
            if (bucket < 30) {
                inside = id;
            }
            if (bucket >= 30) {
                outside = id;
            }
        }
        assertTrue(inside != null && outside != null);
        assertTrue(AskEngineCanary.inCanary(inside, List.of(), 30));
        assertFalse(AskEngineCanary.inCanary(outside, List.of(), 30));
        assertFalse(AskEngineCanary.inCanary(inside, List.of("上一轮历史"), 30));
    }
}
