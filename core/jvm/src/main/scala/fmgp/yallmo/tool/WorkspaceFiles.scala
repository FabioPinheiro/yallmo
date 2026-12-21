package fmgp.yallmo.tool

import fmgp.yallmo.fs.FsError
import zio.*
import zio.stream.ZStream

/** File operations bound to one captured workspace. A cwd is not a root: unrestricted adapters accept relative, parent
  * and absolute paths. Independently rooted capabilities retain their restrictions. Paths use the destination's syntax.
  */
trait WorkspaceFiles {

  /** Resolve one destination and run `use` at most once. The adapter owns the channel through edit validation and
    * replacement and releases it on success, failure or interruption. Neither the file nor its stream may escape the
    * callback. Report uncertain outcomes as sanitized failures; never fall back or replay a dispatched operation.
    */
  def withFile[A](path: String)(use: WorkspaceFiles.File => IO[FsError, A]): IO[FsError, A]
}

object WorkspaceFiles {
  trait File {

    /** Visit direct children sequentially, without retaining an entire remote directory in memory. */
    def foreachEntry(visit: (String, Boolean) => Unit): IO[FsError, Unit]

    /** Stream an existing regular file in bounded chunks. Consumers apply their limits before collecting; early
      * termination must close the reader without draining the file.
      */
    def readBytes: ZStream[Any, FsError, Byte]

    /** Stage complete contents before replacing the destination; never truncate or delete it first. Writes set
      * `createParents` to create missing directories and allow a new file. Edits leave it false and require an existing
      * regular file, after reading and validating the entire bounded input in this same callback.
      */
    def replace(bytes: Chunk[Byte], createParents: Boolean): IO[FsError, Unit]
  }
}
