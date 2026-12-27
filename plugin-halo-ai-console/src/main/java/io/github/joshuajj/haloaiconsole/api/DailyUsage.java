package io.github.joshuajj.haloaiconsole.api;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.joshuajj.haloaiconsole.policy.QuotaPolicy;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** Changes to a single day's counters are applied to one versioned ConfigMap at a time. */
final class DailyUsage {
  private final ObjectMapper mapper;

  DailyUsage(ObjectMapper mapper) {
    this.mapper = mapper;
  }

  void reserve(Map<String, String> data, QuotaPolicy.Limits limits, int consumed,
    int requested, long now, String id, String instance) {
    var times = read(data.getOrDefault("requestTimes", "[]"), new TypeReference<List<Long>>() {});
    var recent = new ArrayList<Long>();
    for (Long time : times) {
      if (time == null || time < 0) throw corrupt();
      if (time >= now - 60_000L) recent.add(time);
    }
    var reservations = reservations(data);
    int running = 0;
    long reserved = 0;
    var entries = reservations.values().iterator();
    while (entries.hasNext()) {
      var item = entries.next();
      if (item == null) throw corrupt();
      if (!Boolean.TRUE.equals(item.get("pending"))) {
        long created = number(item.get("createdAt"));
        if (now - created > Duration.ofHours(6).toMillis()) {
          entries.remove();
          continue;
        }
        running++;
      }
      reserved += number(item.get("tokens"));
      if (reserved < 0 || reserved > Integer.MAX_VALUE) throw corrupt();
    }
    var used = Math.max(consumed, tokens(data));
    try {
      QuotaPolicy.validate(new QuotaPolicy.Snapshot(running, recent.size(), used, (int) reserved, requested), limits);
    } catch (QuotaPolicy.Exceeded exceeded) {
      throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, exceeded.getMessage());
    }
    reservations.put(id, Map.of("tokens", requested, "createdAt", now, "instanceId", instance));
    recent.add(now);
    data.put("tokens", Integer.toString(used));
    data.put("requestTimes", write(recent));
    data.put("reservations", write(reservations));
    data.put("updatedAt", Long.toString(now));
  }

  int tokens(Map<String, String> data) {
    long tokens = number(data.getOrDefault("tokens", "0"));
    if (tokens > Integer.MAX_VALUE) throw corrupt();
    return (int) tokens;
  }

  // Pending charges have a token cost but consume no concurrency slot. Keep them
  // until the receipt and the new total have been written in the same CAS.
  boolean release(Map<String, String> data, String id, int pendingCost) {
    var reservations = reservations(data);
    if (reservations.remove(id) == null) return false;
    if (pendingCost > 0) reservations.put(id, Map.of("pending", true, "tokens", pendingCost));
    data.put("reservations", write(reservations));
    data.put("updatedAt", Long.toString(System.currentTimeMillis()));
    return true;
  }

  private Map<String, Map<String, Object>> reservations(Map<String, String> data) {
    return read(data.getOrDefault("reservations", "{}"), new TypeReference<>() {});
  }

  private long number(Object value) {
    try {
      long number = Long.parseLong(String.valueOf(value));
      if (number >= 0) return number;
    } catch (NumberFormatException invalid) {
      throw corrupt();
    }
    throw corrupt();
  }

  private <T> T read(String text, TypeReference<T> type) {
    try {
      var result = mapper.readValue(text, type);
      if (result == null) throw corrupt();
      return result;
    } catch (java.io.IOException | IllegalArgumentException invalid) {
      throw corrupt();
    }
  }

  private String write(Object value) {
    try {
      return mapper.writeValueAsString(value);
    } catch (java.io.IOException invalid) {
      throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "无法保存用量，请稍后重试。");
    }
  }

  private ResponseStatusException corrupt() {
    return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "用量记录异常，请联系管理员核验后重试。");
  }
}
