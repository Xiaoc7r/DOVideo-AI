package com.example.server.controller;

import com.example.server.common.Result;
import com.example.server.service.ActiveTasks;
import com.example.server.service.AuthService;
import java.util.List;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
public class ActiveTasksController {
  private final ActiveTasks tasks;

  public ActiveTasksController(ActiveTasks tasks) {
    this.tasks = tasks;
  }

  @GetMapping("/analysis/active-tasks")
  public ResponseEntity<Result<List<ActiveTasks.Item>>> active(
      @RequestAttribute(AuthService.REQUEST_USER_ID) Long userId) {
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(Result.ok(tasks.forUser(userId)));
  }
}
