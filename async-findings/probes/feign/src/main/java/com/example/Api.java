package com.example;

import feign.Headers;
import feign.Param;
import feign.QueryMap;
import feign.RequestLine;
import java.util.concurrent.CompletableFuture;

public interface Api {
  @RequestLine("GET /echo/{id}?q={q}")
  @Headers("X-Id: {id}")
  String get(@Param("id") String id, @Param("q") String q);

  @RequestLine("POST /echo/{id}")
  @Headers({"X-Id: {id}", "Content-Type: text/plain"})
  String post(@Param("id") String id, String body);

  @RequestLine("GET /echo/{id}")
  @Headers("X-Id: {id}")
  String bean(@Param("id") String id, @QueryMap Object params);

  @RequestLine("GET /flaky/{id}")
  @Headers("X-Id: {id}")
  String flaky(@Param("id") String id);
}
