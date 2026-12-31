package com.bookfriend.gateway.gateway.service;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.stereotype.Service;

/** Smooth weighted rotation over candidate channels; returns the full fallback order. */
@Service
public class ChannelRouter {

    private final AtomicInteger rotation = new AtomicInteger();

    public List<ChannelBinding> order(List<ChannelBinding> candidates) {
        if (candidates.size() <= 1) {
            return candidates;
        }
        int totalWeight = candidates.stream()
                .mapToInt(binding -> Math.max(1, binding.channel().getWeight()))
                .sum();
        int position = Math.floorMod(rotation.getAndIncrement(), totalWeight);
        int startIndex = 0;
        int cumulative = 0;
        for (int i = 0; i < candidates.size(); i++) {
            cumulative += Math.max(1, candidates.get(i).channel().getWeight());
            if (position < cumulative) {
                startIndex = i;
                break;
            }
        }
        List<ChannelBinding> order = new ArrayList<>(candidates.size());
        for (int i = 0; i < candidates.size(); i++) {
            order.add(candidates.get((startIndex + i) % candidates.size()));
        }
        return order;
    }
}
