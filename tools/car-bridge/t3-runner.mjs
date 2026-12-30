import { spawn } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';
import os from 'node:os';

const T3_BIN = process.env.T3_BIN || path.join(os.homedir(), '.local', 'bin', 't3');
const PROJECT_DIR = process.env.CAR_BRIDGE_PROJECT || path.join(os.homedir(), 'projects', 'hizpo-re');

function runCmd(bin, args, { cwd = PROJECT_DIR, timeoutMs = 15 * 60 * 1000, env = process.env } = {}) {
  return new Promise((resolve, reject) => {
    const child = spawn(bin, args, { cwd, env, stdio: ['ignore', 'pipe', 'pipe'] });
    let stdout = '';
    let stderr = '';
    const timer = setTimeout(() => {
      child.kill('SIGTERM');
      reject(new Error(`${bin} timed out after ${Math.round(timeoutMs / 1000)}s`));
    }, timeoutMs);

    child.stdout.on('data', (d) => { stdout += d.toString('utf8'); });
    child.stderr.on('data', (d) => { stderr += d.toString('utf8'); });
    child.on('error', (err) => {
      clearTimeout(timer);
      reject(err);
    });
    child.on('close', (code) => {
      clearTimeout(timer);
      resolve({ code, stdout, stderr });
    });
  });
}

export function discoverInstalledProviders() {
  const dir = path.join(os.homedir(), '.t3', 'userdata', 'providers');
  try {
    return fs.readdirSync(dir, { withFileTypes: true })
      .filter((e) => e.isDirectory())
      .map((e) => e.name);
  } catch {
    return [];
  }
}

export async function listThreads(projectDir = PROJECT_DIR) {
  const res = await runCmd(T3_BIN, ['thread', 'list', '--project', projectDir, '--json'], { timeoutMs: 30000 });
  if (res.code !== 0) {
    throw new Error(res.stderr.trim() || res.stdout.trim() || `t3 thread list exited ${res.code}`);
  }
  try {
    return JSON.parse(res.stdout);
  } catch {
    return [];
  }
}

export async function showThread(threadId) {
  const res = await runCmd(T3_BIN, ['thread', 'show', threadId, '--json'], { timeoutMs: 30000 });
  if (res.code !== 0) {
    throw new Error(res.stderr.trim() || res.stdout.trim() || `t3 thread show exited ${res.code}`);
  }
  return JSON.parse(res.stdout);
}

/**
 * Builds a minimal, prompt-cache-friendly Car Bridge message.
 * All static Car Mode rules live once in AGENTS.md (cached in the system prefix), so turns stay
 * clean and readable in T3 Code with ~95% fewer wrapper tokens.
 */
export function buildCarPrompt({ userText, adbConnected, adbAddr, isApproval, isFollowUp, workspaceMode, approvalNote }) {
  const adbTag = adbConnected ? `adb=${adbAddr}` : 'adb=offline';
  if (isApproval) {
    const mode = workspaceMode === 'worktree' ? 'branch' : 'main';
    return approvalNote
      ? `[CAR APPROVED mode=${mode} ${adbTag}]\n${approvalNote}`
      : `[CAR APPROVED mode=${mode} ${adbTag}]`;
  }
  if (isFollowUp) {
    return userText;
  }
  return `[CAR ${adbTag}]\n${userText}`;
}

export function parseStructuredReply(reply) {
  const text = (reply || '').trim();
  const modeMatch = text.match(/^MODE:\s*(ANSWER|PLAN|READY_TO_APPLY)\b/im);
  const targetsMatch = text.match(/^TARGETS:\s*([^\n\r]+)/im);
  const spokenMatch = text.match(/^SPOKEN:\s*([^\n\r]+)/im);

  const mode = modeMatch ? modeMatch[1].toUpperCase() : 'ANSWER';
  const rawTargets = targetsMatch ? targetsMatch[1].trim().toLowerCase() : '';
  const targets = [];
  if (rawTargets.includes('both')) {
    targets.push('launcher', 'aa-receiver');
  } else {
    if (rawTargets.includes('launcher')) targets.push('launcher');
    if (rawTargets.includes('aa-receiver') || rawTargets.includes('aa')) targets.push('aa-receiver');
    if (rawTargets.includes('system')) targets.push('system');
  }

  let spoken = spokenMatch ? spokenMatch[1].trim() : '';
  if (!spoken) {
    // Fallback: first non-empty non-header sentence up to 220 chars
    const cleaned = text
      .replace(/^MODE:.*$/gim, '')
      .replace(/^TARGETS:.*$/gim, '')
      .replace(/^SPOKEN:.*$/gim, '')
      .replace(/[#*`]/g, '')
      .trim();
    spoken = cleaned.split(/\n+/)[0]?.slice(0, 220) || 'Done.';
  }

  return { mode, targets, spoken, fullReply: text };
}

export async function startOrSendThread({
  threadId,
  projectDir = PROJECT_DIR,
  message,
  provider,
  model,
  options = [],
  worktreeBranch,
  title,
}) {
  const args = threadId
    ? ['thread', 'send', '--wait', '--json', threadId, message]
    : ['thread', 'start', '--wait', '--json'];

  if (!threadId) {
    if (provider) args.push('--provider', provider);
    if (model) args.push('--model', model);
    for (const opt of options) {
      if (opt) args.push('--option', opt);
    }
    if (worktreeBranch) {
      args.push('--worktree', 'HEAD', '--branch', worktreeBranch);
    }
    if (title) {
      args.push('--title', title);
    } else {
      args.push('--generate-title');
    }
    args.push(projectDir, message);
  }

  const res = await runCmd(T3_BIN, args, { cwd: projectDir, timeoutMs: 20 * 60 * 1000 });
  if (res.code !== 0) {
    throw new Error(res.stderr.trim() || res.stdout.trim() || `t3 thread command exited ${res.code}`);
  }
  const parsed = JSON.parse(res.stdout.trim());
  if (parsed.error) {
    throw new Error(typeof parsed.error === 'string' ? parsed.error : JSON.stringify(parsed.error));
  }
  return parsed;
}
