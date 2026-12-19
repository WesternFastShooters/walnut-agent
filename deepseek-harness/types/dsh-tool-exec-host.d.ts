export interface OptionalToolExecHostService {
  readonly allowHostSwitch: boolean
  readonly localAlias: string
}

declare module '@deepseek-ai/cordis' {
  interface Context {
    toolExecHosts: OptionalToolExecHostService
  }
}
