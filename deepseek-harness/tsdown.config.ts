import { globSync } from 'node:fs'
import ts from 'typescript'
import { defineConfig } from 'tsdown'
import { workspacePackageGlobs } from './scripts/workspace-package-globs.ts'

const TYPESCRIPT_MODULE = /^[^?]*\.[cm]?tsx?(?:\?|$)/
const DECORATOR_SYNTAX = /^\s*@[A-Za-z_$][\w$]*/m

function decoratorPlugin() {
  return {
    name: 'dsh-decorators',
    transform: {
      filter: { id: TYPESCRIPT_MODULE },
      handler(code: string, id: string) {
        if (!TYPESCRIPT_MODULE.test(id) || !DECORATOR_SYNTAX.test(code)) return
        const file = id.replace(/\?.*$/su, '')
        const result = ts.transpileModule(code, {
          fileName: file,
          compilerOptions: {
            target: ts.ScriptTarget.ES2024,
            module: ts.ModuleKind.ESNext,
            sourceMap: true,
          },
        })
        return {
          code: result.outputText.replace(/\n?\/\/# sourceMappingURL=.*$/u, '\n'),
          map: result.sourceMapText,
        }
      },
    },
  }
}

export default defineConfig(() => {
  const packages = workspacePackageGlobs(
    globSync(['vendor/*/package.json', 'packages/*/*/package.json'], { cwd: import.meta.dirname }),
  )
  return {
    workspace: packages,
    entry: ['lib/types/{index,startup}.js'],
    outDir: 'lib',
    format: ['esm'],
    platform: 'node',
    target: 'es2024',
    fixedExtension: false,
    dts: false,
    clean: false,
    plugins: [decoratorPlugin()],
  }
})
