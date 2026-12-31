package com.bookfriend.gateway.gateway.service;

import com.bookfriend.gateway.gateway.upstream.model.UpstreamChannelRow;
import java.util.List;

/** An active upstream channel together with the models it serves. */
public record ChannelBinding(UpstreamChannelRow channel, List<ModelSpec> models) {}
