// Only published catalog images and matching catalog geometry enter this tab-local cache.
const photos = new Map();
const scenes = new Map();
const objectUrls = new Set();

export async function staticFile(path, options) {
  const response = await fetch(path, options);
  if (!response.ok) throw new Error('Asset unavailable');
  return response;
}

function loadOnce(cache, key, load) {
  if (!cache.has(key)) {
    const pending = load().catch(error => { cache.delete(key); throw error; });
    cache.set(key, pending);
  }
  return cache.get(key);
}

export function publicPhoto(sample) {
  return loadOnce(photos, sample.sha256, async () => {
    const blob = await (await staticFile(sample.url)).blob();
    const url = URL.createObjectURL(blob);
    objectUrls.add(url);
    return { blob, url };
  });
}

function matches(sample, [metadata, buffer]) {
  return metadata.sourceSha256 === sample.sha256 && metadata.count > 0 && metadata.count * 32 === buffer.byteLength;
}

export function keepPublicScene(sample, scene) {
  if (sample && matches(sample, scene)) scenes.set(sample.sha256, Promise.resolve(scene));
}

export function publicScene(sample) {
  return loadOnce(scenes, sample.sha256, async () => {
    const base = '/assets/scenes/' + encodeURIComponent(sample.id) + '/';
    const scene = await Promise.all([
      staticFile(base + 'scene.json', { priority: 'low' }).then(r => r.json()),
      staticFile(base + 'scene.splat', { priority: 'low' }).then(r => r.arrayBuffer()),
    ]);
    if (!matches(sample, scene)) throw new Error('Catalog scene does not match photograph');
    return scene;
  });
}

export function releasePublicAssets() {
  for (const url of objectUrls) URL.revokeObjectURL(url);
  objectUrls.clear();
  photos.clear();
  scenes.clear();
}
