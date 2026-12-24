#!/usr/bin/env node
// 组装 android/game：把 Portable 整合包的 app/ 资源与本地 dist/ 构建产物合并。
// dist 覆盖同名文件（保证 APK 运行的是当前源码构建），资源目录只补缺失。

import fs from 'node:fs'
import fsp from 'node:fs/promises'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const here = path.dirname(fileURLToPath(import.meta.url))
const androidDir = path.resolve(here, '..')
const repoDir = path.resolve(androidDir, '..')
const gameDir = path.join(androidDir, 'game')

const distDir = path.resolve(process.env.TSUKI_DIST_DIR || path.join(repoDir, 'dist'))
const portableDir = process.env.TSUKI_PORTABLE_DIR ? path.resolve(process.env.TSUKI_PORTABLE_DIR) : null

const REQUIRED_MEDIA = ['remake-assets', 'remake-voice', 'static']

function die(msg) {
	console.error(`\n✖ ${msg}\n`)
	process.exit(1)
}

function exists(p) {
	try {
		fs.statSync(p)
		return true
	} catch {
		return false
	}
}

async function copyTree(src, dest, { overwrite }) {
	const entries = await fsp.readdir(src, { withFileTypes: true })
	for (const e of entries) {
		const from = path.join(src, e.name)
		const to = path.join(dest, e.name)
		if (e.isDirectory()) {
			await fsp.mkdir(to, { recursive: true })
			await copyTree(from, to, { overwrite })
		} else if (e.isFile()) {
			if (!overwrite && exists(to)) continue
			await fsp.copyFile(from, to)
		}
	}
}

async function dirSize(dir) {
	let total = 0
	const stack = [dir]
	while (stack.length) {
		const cur = stack.pop()
		let entries
		try {
			entries = await fsp.readdir(cur, { withFileTypes: true })
		} catch {
			continue
		}
		for (const e of entries) {
			const p = path.join(cur, e.name)
			if (e.isDirectory()) stack.push(p)
			else if (e.isFile()) {
				try {
					total += (await fsp.stat(p)).size
				} catch {
					/* skip */
				}
			}
		}
	}
	return total
}

const mb = (n) => `${(n / 1048576).toFixed(1)} MB`

async function main() {
	if (!exists(path.join(distDir, 'index.html'))) {
		die(`找不到前端构建产物 ${distDir}/index.html，请先在仓库根目录执行 npm run build`)
	}
	if (!portableDir) die('未设置 TSUKI_PORTABLE_DIR（指向 1.3 GB Portable.zip 的解压目录）')

	const candidates = [
		path.join(portableDir, 'app'),
		path.join(portableDir, 'Tsukihime-Remaster-AllAges-v1.9.10', 'app'),
		portableDir,
	]
	const sourceApp = candidates.find(
		(p) => exists(path.join(p, 'remake-assets')) && exists(path.join(p, 'index.html')),
	)
	if (!sourceApp) die(`在 ${portableDir} 下找不到整合包的 app/ 目录（需含 index.html 与 remake-assets/）`)

	const missing = REQUIRED_MEDIA.filter((d) => !exists(path.join(sourceApp, d)))
	if (missing.length) die(`整合包 app/ 缺少资源目录：${missing.join(', ')}`)

	await fsp.rm(gameDir, { recursive: true, force: true })
	await fsp.mkdir(gameDir, { recursive: true })

	await copyTree(sourceApp, gameDir, { overwrite: false })
	await copyTree(distDir, gameDir, { overwrite: true })
	await fsp.rm(path.join(gameDir, 'saves'), { recursive: true, force: true })

	const size = await dirSize(gameDir)
	console.log(`✔ android/game 已就绪：${mb(size)}`)
	if (size < 1000 * 1048576) {
		console.warn('⚠ 资源不足 1 GB，请确认 Portable 整合包已完整解压')
	}
}

await main()
