package fmgp.yallmo.server

import munit.ZSuite
import zio.*

final class ServerRestartControlSuite extends ZSuite {
  test("systemd submission is a fixed argv, not a configurable shell command") {
    assertEquals(
      ServerRestartControl.Command,
      List("/usr/bin/systemctl", "--user", "restart", "--no-block", "yallmo-dev.service")
    )
  }

  test("dev restart requires membership in the exact user unit, not a manual or system-level process") {
    assert(
      ServerRestartControl.managedByDevUnit(
        "0::/user.slice/user-1000.slice/user@1000.service/app.slice/yallmo-dev.service"
      )
    )
    assert(
      ServerRestartControl.managedByDevUnit(
        "1:name=systemd:/user.slice/user-1000.slice/user@1000.service/app.slice/yallmo-dev.service/child"
      )
    )
    List(
      "0::/",
      "0::/system.slice/yallmo-dev.service",
      "0::/user.slice/user@1000.service/app.slice/other.service",
      "0::/user.slice/user@1000.service/app.slice/not-yallmo-dev.service",
      "0::/user.slice/user-1000.slice/user@1000.service/app.slice/yallmo-dev.service-other",
      "0::/user.slice/user-1000.slice/user@1000.service/app.slice/other.service/yallmo-dev.service",
      "0::/user.slice/user-1000.slice/user@1001.service/app.slice/yallmo-dev.service",
      "/user.slice/user-1000.slice/user@1000.service/app.slice/yallmo-dev.service",
      "invalid::/user.slice/user-1000.slice/user@1000.service/app.slice/yallmo-dev.service"
    ).foreach { value =>
      assert(!ServerRestartControl.managedByDevUnit(value))
    }
  }

  testZ("portable detection skips proc outside Linux and fails closed for unreadable or unrelated cgroups") {
    val managed = "0::/user.slice/user-1000.slice/user@1000.service/app.slice/yallmo-dev.service"
    for {
      reads <- Ref.make(0)
      read = reads.update(_ + 1).as(managed)
      other <- ZIO.foreach(List("Mac OS X", "Windows", "linux"))(ServerRestartControl.detect(_, read))
      skipped <- reads.get
      missing <- ServerRestartControl.detect("Linux", ZIO.fail(new java.io.IOException("synthetic missing proc")))
      manual <- ServerRestartControl.detect("Linux", ZIO.succeed("0::/"))
      system <- ServerRestartControl.detect("Linux", ZIO.succeed("0::/system.slice/yallmo-dev.service"))
      supported <- ServerRestartControl.detect("Linux", read)
      count <- reads.get
    } yield {
      assert(other.forall(_.isEmpty))
      assertEquals(skipped, 0)
      assertEquals(missing, None)
      assertEquals(manual, None)
      assertEquals(system, None)
      assert(supported.nonEmpty) // Detection constructs support but never submits a restart command.
      assertEquals(count, 1)
    }
  }

  testZ("concurrent requests and subsequent requests submit only once for this process") {
    for {
      calls <- Ref.make(0)
      control <- ServerRestartControl.make(calls.update(_ + 1))
      _ <- ZIO.collectAllParDiscard(List.fill(20)(control.request))
      _ <- control.request
      count <- calls.get
    } yield assertEquals(count, 1)
  }

  testZ("a failed or uncertain submission is cached, never automatically repeated") {
    for {
      calls <- Ref.make(0)
      control <- ServerRestartControl.make(calls.update(_ + 1) *> ZIO.fail(new RuntimeException("synthetic failure")))
      first <- control.request.exit
      second <- control.request.exit
      count <- calls.get
    } yield {
      assert(first.isFailure)
      assertEquals(second, first)
      assertEquals(count, 1)
    }
  }

  testZ("disconnect interruption cannot cancel an admitted submission or allow a second command") {
    for {
      started <- Promise.make[Nothing, Unit]
      release <- Promise.make[Nothing, Unit]
      calls <- Ref.make(0)
      control <- ServerRestartControl.make(calls.update(_ + 1) *> started.succeed(()) *> release.await)
      request <- control.request.fork
      _ <- started.await
      interruption <- request.interrupt.fork
      _ <- release.succeed(())
      _ <- interruption.join
      _ <- control.request
      count <- calls.get
    } yield assertEquals(count, 1)
  }
}
