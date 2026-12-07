const MAX_PNG_BYTES = 110_000
const TARGET_PNG_BYTES = 90_000

function replaceWithPlaceholder(doc, element, label) {
  const rect = element.getBoundingClientRect()
  const placeholder = doc.createElement('div')
  placeholder.setAttribute('role', 'img')
  placeholder.setAttribute('aria-label', label)
  placeholder.style.cssText = [
    'display:flex',
    'align-items:center',
    'justify-content:center',
    'box-sizing:border-box',
    'overflow:hidden',
    'background:#8882',
    'color:inherit',
    'text-align:center',
    'padding:12px',
    `width:${Math.max(0, rect.width)}px`,
    `height:${Math.max(0, rect.height)}px`,
  ].join(';')
  placeholder.textContent = label
  element.replaceWith(placeholder)
}

function sanitizeClonedReader(doc, clonedRoot, sourceRoot, viewport) {
  const sourceImages = [...sourceRoot.querySelectorAll('img')]
  const clonedImages = [...clonedRoot.querySelectorAll('img')]
  for (let i = 0; i < clonedImages.length; i++) {
    const image = clonedImages[i]
    const source = sourceImages[i]
    image.removeAttribute('srcset')
    image.removeAttribute('sizes')
    image.removeAttribute('crossorigin')
    if (!source) continue

    const rect = source.getBoundingClientRect()
    if (
      rect.right <= viewport.left || rect.left >= viewport.right ||
      rect.bottom <= viewport.top || rect.top >= viewport.bottom
    ) {
      image.removeAttribute('src')
      image.style.setProperty('visibility', 'hidden')
      continue
    }
    // Use the candidate that was actually rendered in the live reader. With
    // useCORS + allowTaint:false, non-CORS images are omitted by html2canvas
    // instead of contaminating the result canvas.
    const src = source.currentSrc || source.src
    if (src) image.setAttribute('src', src)
  }

  clonedRoot.querySelectorAll('video, audio, iframe, object, embed, canvas').forEach(element => {
    const label = element.matches('video')
      ? '视频内容（截图不包含动态画面）'
      : element.matches('audio')
        ? '音频内容（截图不包含播放控件）'
        : element.matches('canvas')
          ? '画布内容（截图已省略）'
          : '嵌入内容（截图已省略）'
    replaceWithPlaceholder(doc, element, label)
  })

  // SVG can itself contain cross-origin <image>, <use>, or foreignObject
  // references. html2canvas safely paints ordinary inline SVG, but removing
  // these resource-bearing children avoids a nested resource taint path.
  clonedRoot.querySelectorAll('svg image, svg foreignObject').forEach(element => element.remove())
  clonedRoot.querySelectorAll('svg use').forEach(element => {
    const href = element.getAttribute('href') || element.getAttributeNS('http://www.w3.org/1999/xlink', 'href') || ''
    if (href && !href.startsWith('#')) element.remove()
  })
}

function canvasToBlob(canvas) {
  return new Promise((resolve, reject) => {
    try {
      canvas.toBlob(blob => blob ? resolve(blob) : reject(new Error('网页截图编码失败')), 'image/png')
    } catch (error) {
      reject(error)
    }
  })
}

function blobToBase64(blob) {
  return blob.arrayBuffer().then(buffer => {
    const bytes = new Uint8Array(buffer)
    let binary = ''
    const chunkSize = 0x8000
    for (let i = 0; i < bytes.length; i += chunkSize) {
      binary += String.fromCharCode(...bytes.subarray(i, i + chunkSize))
    }
    return btoa(binary)
  })
}

/** Capture the reader's visible DOM viewport as a bounded PNG for MCP ImageContent. */
export async function captureDshReaderSnapshot(root, maxWidth = 480) {
  if (!root?.ownerDocument || !root.isConnected) throw new Error('网页阅读区域已关闭')
  const doc = root.ownerDocument
  const win = doc.defaultView
  if (!win) throw new Error('浏览器窗口不可用')

  const rect = root.getBoundingClientRect()
  const left = Math.max(0, rect.left)
  const top = Math.max(0, rect.top)
  const right = Math.min(win.innerWidth, rect.right)
  const bottom = Math.min(win.innerHeight, rect.bottom)
  const width = Math.floor(right - left)
  const height = Math.floor(bottom - top)
  if (width < 1 || height < 1) throw new Error('阅读内容当前不在可见区域')

  const style = win.getComputedStyle(root)
  const parentBackground = win.getComputedStyle(root.closest('.chapter-wrapper') || doc.body).backgroundColor
  const background = style.backgroundColor && style.backgroundColor !== 'rgba(0, 0, 0, 0)'
    ? style.backgroundColor
    : parentBackground && parentBackground !== 'rgba(0, 0, 0, 0)'
      ? parentBackground
      : '#ffffff'
  const maxOutputWidth = Math.max(160, Math.min(1200, Math.floor(maxWidth || 480)))
  const scale = Math.min(1, maxOutputWidth / width)
  const viewport = { left, top, right, bottom }

  // Do not use SVG foreignObject here: Chromium marks its rasterized result as
  // origin-unclean even for text-only HTML, so canvas.toBlob always throws.
  // Load the rasterizer only when an MCP screenshot is requested.
  const { default: html2canvas } = await import('html2canvas')
  const rendered = await html2canvas(root, {
    allowTaint: false,
    backgroundColor: background,
    foreignObjectRendering: false,
    imageTimeout: 1500,
    logging: false,
    scale,
    useCORS: true,
    windowWidth: win.innerWidth,
    windowHeight: win.innerHeight,
    scrollX: win.scrollX,
    scrollY: win.scrollY,
    x: left - rect.left,
    y: top - rect.top,
    width,
    height,
    onclone: (clonedDoc, clonedRoot) => sanitizeClonedReader(clonedDoc, clonedRoot, root, viewport),
  })

  // html2canvas renders directly into a clean canvas (rather than drawing a
  // foreignObject image). Downsample that safe raster until the MCP payload is
  // small enough, without rerendering the DOM at each compression step.
  let outputCanvas = rendered
  let blob = await canvasToBlob(outputCanvas)
  while (blob.size > TARGET_PNG_BYTES && outputCanvas.width > 160) {
    const nextScale = Math.max(160 / rendered.width, Math.min(0.9, Math.sqrt(TARGET_PNG_BYTES / blob.size) * 0.9))
    const nextWidth = Math.max(160, Math.floor(rendered.width * nextScale))
    const nextHeight = Math.max(1, Math.floor(rendered.height * nextWidth / rendered.width))
    if (nextWidth >= outputCanvas.width) break
    const smaller = doc.createElement('canvas')
    smaller.width = nextWidth
    smaller.height = nextHeight
    const context = smaller.getContext('2d', { alpha: false })
    if (!context) throw new Error('浏览器 Canvas 不可用')
    context.fillStyle = background
    context.fillRect(0, 0, nextWidth, nextHeight)
    context.drawImage(rendered, 0, 0, nextWidth, nextHeight)
    outputCanvas = smaller
    blob = await canvasToBlob(outputCanvas)
  }
  if (blob.size > MAX_PNG_BYTES) throw new Error('截图数据过大，请缩小阅读区域或隐藏大图后重试')

  return {
    mimeType: 'image/png',
    data: await blobToBase64(blob),
    width: outputCanvas.width,
    height: outputCanvas.height,
  }
}


