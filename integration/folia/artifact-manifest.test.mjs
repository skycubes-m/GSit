import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'
import { mkdtemp, mkdir, rm, writeFile } from 'node:fs/promises'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import test from 'node:test'
import {
  ARTIFACT_KIND,
  createArtifactManifest,
  listRelevantInputs,
  validateArtifactManifest,
  writeArtifactManifest
} from './artifact-manifest.mjs'

async function createFixture() {
  const repositoryRoot = await mkdtemp(join(tmpdir(), 'gsit-artifact-manifest-'))
  execFileSync('git', ['init', '--quiet'], { cwd: repositoryRoot })
  const trackedInput = 'core/src/main/java/Fixture.java'
  const untrackedInput = 'integration/folia/probe/src/main/java/ProbeFixture.java'
  const ignoredInput = 'core/src/main/java/IgnoredFixture.java'
  await mkdir(join(repositoryRoot, 'core/src/main/java'), { recursive: true })
  await mkdir(join(repositoryRoot, 'integration/folia/probe/src/main/java'), { recursive: true })
  await mkdir(join(repositoryRoot, 'integration/folia/build/focused-26.3'), { recursive: true })
  await writeFile(join(repositoryRoot, trackedInput), 'class Fixture { int value = 1; }\n')
  await writeFile(join(repositoryRoot, untrackedInput), 'class ProbeFixture {}\n')
  await writeFile(join(repositoryRoot, '.gitignore'), `${ignoredInput}\n`)
  await writeFile(join(repositoryRoot, ignoredInput), 'class IgnoredFixture {}\n')
  await writeFile(join(repositoryRoot, 'integration/folia/build/focused-26.3/generated.jar'), 'generated')
  execFileSync('git', ['add', trackedInput, '.gitignore'], { cwd: repositoryRoot })
  const artifacts = {
    gsit: join(repositoryRoot, 'integration/folia/build/focused-26.3/GSit-test.jar'),
    probe: join(repositoryRoot, 'integration/folia/build/focused-26.3/probe-test.jar')
  }
  await writeFile(artifacts.gsit, 'gsit artifact')
  await writeFile(artifacts.probe, 'probe artifact')
  return { repositoryRoot, trackedInput, untrackedInput, ignoredInput, artifacts }
}

async function withFixture(run) {
  const fixture = await createFixture()
  try {
    await run(fixture)
  } finally {
    await rm(fixture.repositoryRoot, { recursive: true, force: true })
  }
}

test('manifest reuse requires the same revision and tracked, dirty, and untracked inputs', async () => {
  await withFixture(async ({ repositoryRoot, trackedInput, untrackedInput, ignoredInput, artifacts }) => {
    const manifestPath = join(repositoryRoot, 'integration/folia/build/focused-26.3/manifest.json')
    const sourceRevision = 'a'.repeat(40)
    const manifest = await createArtifactManifest({ repositoryRoot, sourceRevision, artifacts })
    assert.equal(manifest.artifactKind, ARTIFACT_KIND)
    assert.ok(manifest.sourceFileCount >= 3)
    assert.ok(listRelevantInputs(repositoryRoot).includes(untrackedInput))
    assert.ok(listRelevantInputs(repositoryRoot).includes(ignoredInput))
    assert.ok(!listRelevantInputs(repositoryRoot).some(file => file.includes('/build/')))
    await writeArtifactManifest(manifestPath, manifest)
    assert.equal((await validateArtifactManifest({ manifestPath, repositoryRoot, sourceRevision, artifacts })).artifactKind, ARTIFACT_KIND)

    await assert.rejects(
      validateArtifactManifest({ manifestPath, repositoryRoot, sourceRevision: 'b'.repeat(40), artifacts }),
      /source revision differs/
    )

    await writeFile(join(repositoryRoot, trackedInput), 'class Fixture { int value = 2; }\n')
    await assert.rejects(
      validateArtifactManifest({ manifestPath, repositoryRoot, sourceRevision, artifacts }),
      /build inputs differ/
    )

    await writeFile(join(repositoryRoot, trackedInput), 'class Fixture { int value = 1; }\n')
    await writeFile(join(repositoryRoot, untrackedInput), 'class ProbeFixture { int value = 2; }\n')
    await assert.rejects(
      validateArtifactManifest({ manifestPath, repositoryRoot, sourceRevision, artifacts }),
      /build inputs differ/
    )

    await writeFile(join(repositoryRoot, trackedInput), 'class Fixture { int value = 1; }\n')
    await writeFile(join(repositoryRoot, untrackedInput), 'class ProbeFixture {}\n')
    await writeFile(join(repositoryRoot, ignoredInput), 'class IgnoredFixture { int value = 2; }\n')
    await assert.rejects(
      validateArtifactManifest({ manifestPath, repositoryRoot, sourceRevision, artifacts }),
      /build inputs differ/
    )
  })
})

test('manifest and artifact tampering or absence fail closed', async () => {
  await withFixture(async ({ repositoryRoot, artifacts }) => {
    const manifestPath = join(repositoryRoot, 'integration/folia/build/focused-26.3/manifest.json')
    const sourceRevision = 'c'.repeat(40)
    const manifest = await createArtifactManifest({ repositoryRoot, sourceRevision, artifacts })
    await writeArtifactManifest(manifestPath, manifest)

    await writeFile(manifestPath, JSON.stringify({ ...manifest, sourceFingerprint: '0'.repeat(64) }))
    await assert.rejects(
      validateArtifactManifest({ manifestPath, repositoryRoot, sourceRevision, artifacts }),
      /build inputs differ/
    )

    await writeArtifactManifest(manifestPath, manifest)
    await writeFile(artifacts.gsit, 'tampered artifact')
    await assert.rejects(
      validateArtifactManifest({ manifestPath, repositoryRoot, sourceRevision, artifacts }),
      /gsit artifact checksum differs/
    )

    await writeFile(artifacts.gsit, 'gsit artifact')
    await writeArtifactManifest(manifestPath, manifest)
    await rm(artifacts.probe)
    await assert.rejects(
      validateArtifactManifest({ manifestPath, repositoryRoot, sourceRevision, artifacts }),
      /probe artifact is missing/
    )

    await rm(manifestPath)
    await assert.rejects(
      validateArtifactManifest({ manifestPath, repositoryRoot, sourceRevision, artifacts }),
      /manifest is missing/
    )
  })
})
