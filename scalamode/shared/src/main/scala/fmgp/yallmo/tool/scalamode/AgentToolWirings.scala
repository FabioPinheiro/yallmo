package fmgp.yallmo.tool.scalamode

import fmgp.yallmo.tool.scalamode.execution.{ScalaExecutor}

import fmgp.yallmo.fs.{FsRead, FsWrite}
import fmgp.yallmo.model.YallmoError
import fmgp.yallmo.orchestration.*
import fmgp.yallmo.tool.*
import zio.*

/** Explicit resolution-time utilities; neither stage installs listeners or consults a global catalog. */
object AgentToolWirings {

  /** Resolve the executable and inspection definition together, preserving guards and service descriptors. */
  def withExecutionEnvironment(selected: ScalaExecutionEnvironment, executor: ScalaExecutor): ToolWiring = tools =>
    ZIO.foreach(tools) { tool =>
      if tool.name != ToolKey.Scalamode then ZIO.succeed(tool)
      else
        ZIO
          .foreach(tool.functions) { function =>
            ScalamodeFunction.from(function).flatMap(_.withExecutionEnvironment(selected, executor)) match {
              case Some(bound)                                       => ZIO.succeed(bound)
              case None if selected == ScalaExecutionEnvironment.Jvm => ZIO.succeed(function)
              case None                                              =>
                ZIO.fail(
                  YallmoError.InvalidConfig(
                    "Selected Scalamode implementation does not support execution environment selection"
                  )
                )
            }
          }
          .map { functions =>
            AgentTool(ToolDefinition(tool.name, functions.map(_.definition).toSet), functions)
          }
    }

  /** Default services remain host-side. Read and full mutation APIs each require both the corresponding native
    * permissions and explicit rooted capabilities. The trusted native readFile/listFiles wiring below is independent.
    */
  def withDefaults(
      executor: ScalaExecutor,
      filesystem: Option[FsRead] = None,
      filesystemWrite: Option[FsWrite] = None
  ): ToolWiring = tools => {
    def permitted(group: ToolKey) = tools.filter(_.name == group).flatMap(_.functions.map(_.definition.name)).toSet
    filesystem match {
      case Some(read) if permitted(ToolKey.Filesystem).contains(FilesystemToolDefinition.Read) =>
        val mutations = Set(FilesystemWriteToolDefinition.Write, FilesystemWriteToolDefinition.Edit)
        val write = filesystemWrite.filter(_ => mutations.subsetOf(permitted(ToolKey.FilesystemWrite)))
        withServiceInternal(FilesystemService.default(read, write), executor)(tools)
      case _ => withHelloWorld(executor)(tools)
    }
  }

  /** Bind the pure greeting inside Scalamode, never as a separate native tool. Missing Scalamode and existing custom
    * service bindings are preserved. Reapplying the wiring is an identity operation.
    */
  def withHelloWorld(executor: ScalaExecutor): ToolWiring =
    withServiceInternal(HelloWorldService, executor)

  /** Rebind only explicitly integrated built-in defaults, retaining guards. Opaque/default-looking custom closures are
    * not replaceable. Service-bound integrated functions retain their exact binding on executor substitution.
    */
  def withService(
      service: ScalamodeService,
      executor: ScalaExecutor
  ): ToolWiring = withServiceInternal(service, executor)

  private def withServiceInternal(
      service: ScalamodeService,
      executor: ScalaExecutor
  ): ToolWiring = tools => {
    val binding = new ScalamodeFunction.DefaultBinding[Any] {
      def bind(settings: ScalamodeFunction.Settings) =
        ScalamodePlan(settings, Some(service)).function(executor)
    }
    val replacements = tools
      .filter(_.name == ToolKey.Scalamode)
      .flatMap(_.functions)
      .flatMap(existing => ScalamodeFunction.from(existing).flatMap(_.bindDefaultScalamode(binding)).map(existing -> _))
      .toMap
    if replacements.isEmpty then ZIO.succeed(tools)
    else
      ZIO.succeed(tools.map { tool =>
        if tool.name != ToolKey.Scalamode then tool
        else {
          val functions = tool.functions.map(existing => replacements.getOrElse(existing, existing))
          AgentTool(ToolDefinition(tool.name, functions.map(_.definition).toSet), functions)
        }
      })
  }

  /** Replace only the selected default Scalamode definition with exact already-permitted native read/list bindings.
    * Missing tools/reads and custom Scalamode bindings are identity operations. Trusted captured code remains
    * authoritative; filtering cannot inspect hidden capabilities in closures. The caller owns the RPC listener.
    */
  def withFilesystem(
      executor: ScalaExecutor,
      route: ScalamodePlatform.RpcRoute,
      endpoint: String
  ): ToolWiring = tools => {
    val reads = tools
      .filter(_.name == ToolKey.Filesystem)
      .flatMap(_.functions)
      .filter(function =>
        Set(FilesystemToolDefinition.ReadFile, FilesystemToolDefinition.ListFiles).contains(function.definition.name)
      )
    if reads.isEmpty then ZIO.succeed(tools)
    else {
      val binding = new ScalamodeFunction.DefaultBinding[RunContext] {
        def bind(settings: ScalamodeFunction.Settings) = dynamicReads(settings, executor, reads, route, endpoint)
      }
      val replacements = tools
        .filter(_.name == ToolKey.Scalamode)
        .flatMap(_.functions)
        .flatMap { function =>
          ScalamodeFunction.from(function).flatMap(_.bindDefaultScalamode(binding)).map(function -> _)
        }
        .toMap
      if replacements.isEmpty then ZIO.succeed(tools)
      else
        ZIO.succeed(tools.map { tool =>
          if tool.name != ToolKey.Scalamode then tool
          else {
            val functions = tool.functions.map(function => replacements.getOrElse(function, function))
            AgentTool(ToolDefinition(tool.name, functions.map(_.definition).toSet), functions)
          }
        })
    }
  }

  /** Opt into structured FsRead and, only when explicitly supplied, FsWrite-backed services. Both native read/list
    * functions and default Scalamode must survive filtering. Partial native grants continue to use withFilesystem.
    *
    * Unlike withFilesystem this grants the supplied raw capabilities, not the native functions' captured behavior. The
    * trusted caller must supply the intended agent root and explicitly authorize any write capability.
    */
  def withFilesystemServices(
      read: FsRead,
      write: Option[FsWrite],
      executor: ScalaExecutor,
      route: ScalamodePlatform.RpcRoute,
      endpoint: String
  ): ToolWiring = tools => {
    val permitted = tools.filter(_.name == ToolKey.Filesystem).flatMap(_.functions.map(_.definition.name)).toSet
    if !Set(FilesystemToolDefinition.ReadFile, FilesystemToolDefinition.ListFiles).subsetOf(permitted) then
      ZIO.succeed(tools)
    else {
      val service = write match {
        case None        => FilesystemService.read(read, route, endpoint)
        case Some(value) => FilesystemService.readWrite(read, value, route, endpoint)
      }
      withService(service, executor)(tools)
    }
  }

  private def dynamicReads(
      settings: ScalamodeFunction.Settings,
      executor: ScalaExecutor,
      reads: Seq[AgentFunction[RunContext]],
      route: ScalamodePlatform.RpcRoute,
      endpoint: String
  ): ScalamodeFunction[RunContext] = new ScalamodeFunction[RunContext] {
    // Documentation and schema depend only on declared native functions, not on the active transcript.
    val definition = ScalamodeToolDefinition.forEnvironment(
      settings.executionEnvironment,
      Seq(readInspection(reads.map(_.definition)))
    )
    override def executionEnvironment = Some(settings.executionEnvironment)
    override def withExecutor(replacement: ScalaExecutor) =
      Some(dynamicReads(settings, replacement, reads, route, endpoint))
    override def withExecutionEnvironment(selected: ScalaExecutionEnvironment, replacement: ScalaExecutor) =
      Some(dynamicReads(settings.copy(executionEnvironment = selected), replacement, reads, route, endpoint))
    override def bindDefaultScalamode[R1 <: RunContext](binding: ScalamodeFunction.DefaultBinding[R1]) = None
    def execute(call: ExternalFunctionCall) = ZIO.serviceWithZIO[RunContext] { current =>
      val bound = reads.map(function => AgentFunction.provideEnvironment(function, ZEnvironment(current)))
      ScalamodePlan(settings, Some(readService(bound, route, endpoint))).function(executor).execute(call)
    }
  }

  private def readInspection(reads: Seq[FunctionToolDefinition]): ScalamodeServiceApi = {
    val canRead = reads.exists(_.name == FilesystemToolDefinition.ReadFile)
    val canList = reads.exists(_.name == FilesystemToolDefinition.ListFiles)
    val apiView = if canRead && canList then "NativeReadTools"
    else if canRead then "NativeReadFile"
    else if canList then "NativeListFiles"
    else "scala.Unit"
    val scalaApi: Option[String] = Some(
      (Seq(
        "package fmgp.yallmo.tool.scalamode",
        "",
        "import zio.IO",
        "",
        "final case class ReadToolError(kind: String, message: String)",
        ""
      ) ++
        Option.when(canRead)(
          "trait NativeReadFile {\n  def readFile(path: String): IO[ReadToolError, String]\n}"
        ) ++
        Option.when(canList)(
          "trait NativeListFiles {\n  def listFiles(path: String): IO[ReadToolError, String]\n}"
        ) ++
        Option.when(canRead && canList)("trait NativeReadTools extends NativeReadFile with NativeListFiles") ++
        Seq("", s"// Available in the snippet as: reads: ${if canRead || canList then apiView else "Unit"}"))
        .mkString("\n")
    )
    val apiDocs = (Seq(
      "Plain values and ZIO[Any, E, A] effects are supported; no environment is provided.",
      "ReadToolError(kind, message) preserves native failure kind/message; infrastructure errors use RpcError.",
      "Paths and output follow the exact selected native tools. Results are tool text, not decoded JSON or structured listings."
    ) ++ reads.map(function =>
      s"reads.${function.name.value}(path: String): ZIO[Any, ReadToolError, String]. ${function.description} " +
        (if function.name == FilesystemToolDefinition.ReadFile then "Normally UTF-8 file contents."
         else "Normally newline-separated direct entry names.")
    )).mkString(" ")
    ScalamodeServiceApi(
      "reads",
      List(if canRead || canList then "fmgp.yallmo.tool.scalamode." + apiView else apiView),
      apiDocs,
      scalaApi
    )
  }

  private[scalamode] def readService(
      reads: Seq[AgentFunction[Any]],
      route: ScalamodePlatform.RpcRoute,
      endpoint: String
  ): ScalamodeService = {
    val selected = reads.map(function => function.definition.name -> function).toMap
    val canRead = selected.contains(FilesystemToolDefinition.ReadFile)
    val canList = selected.contains(FilesystemToolDefinition.ListFiles)
    def invoke(key: FunctionKey, path: String): IO[ReadToolError, String] =
      selected.get(key) match {
        case None           => ZIO.fail(ReadToolError("Denied", s"Operation ${key.value} is not permitted"))
        case Some(function) =>
          val args = ujson.write(ujson.Obj("path" -> path))
          (ZIO
            .fromEither(FunctionToolDefinition.validateArgument(args, function.definition.inputSchema))
            .mapError(YallmoError.InvalidToolArguments(key, _)) *>
            function.execute(ExternalFunctionCall(key, args)))
            .map(_.text)
            .mapError(error => ReadToolError(error.getClass.getSimpleName, error.getMessage))
      }
    val api = new NativeReadTools {
      def readFile(path: String) = invoke(FilesystemToolDefinition.ReadFile, path)
      def listFiles(path: String) = invoke(FilesystemToolDefinition.ListFiles, path)
    }
    val (apiView, runnerMethod) = (canRead, canList) match {
      case (true, true)   => "NativeReadTools" -> "run"
      case (true, false)  => "NativeReadFile" -> "runReadFile"
      case (false, true)  => "NativeListFiles" -> "runListFiles"
      case (false, false) => "scala.Unit" -> "runPure"
    }
    new ScalamodeService {
      private val description = readInspection(reads.map(_.definition))
      override val scalaApi = description.scalaApi
      val apiDocs = description.description
      override val rpcBinding =
        Option.when(canRead || canList)(
          ScalamodeService.RpcBinding(endpoint, route, NativeReadToolsRuntime.contract.bind(api))
        )
      val binding = ScalamodeService.Binding(
        parameter = "reads",
        apiTypes = Seq(if canRead || canList then "fmgp.yallmo.tool.scalamode." + apiView else apiView),
        runner = (if canRead || canList then "fmgp.yallmo.tool.scalamode.NativeReadToolsRuntime."
                  else "fmgp.yallmo.tool.scalamode.runtime.ScalaRuntime.") + runnerMethod,
        errorType = "fmgp.yallmo.tool.scalamode.ReadToolError"
      )
    }
  }
}
