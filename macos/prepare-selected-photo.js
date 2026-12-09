// Run with macOS osascript -l JavaScript. ImageIO reads one supplied file and writes one new image.
ObjC.import('Foundation');
ObjC.import('CoreGraphics');
ObjC.import('ImageIO');

function run(args) {
    const source = $.CGImageSourceCreateWithURL($.NSURL.fileURLWithPath($(args[0])), null);
    const type = ObjC.unwrap(ObjC.castRefToObject($.CGImageSourceGetType(source)));
    if (!['public.jpeg', 'public.png', 'public.heic', 'public.heif', 'public.avif',
            'public.tiff', 'org.webmproject.webp'].includes(type)) throw new Error('unsupported_image');
    const index = $.CGImageSourceGetPrimaryImageIndex(source);
    const info = ObjC.castRefToObject($.CGImageSourceCopyPropertiesAtIndex(source, index, null));
    const w = Number(ObjC.unwrap(info.objectForKey($('PixelWidth'))));
    const h = Number(ObjC.unwrap(info.objectForKey($('PixelHeight'))));
    if (!(w > 0 && h > 0 && w <= 32768 && h <= 32768 && w * h <= 64000000)) throw new Error('image_dimensions');
    const image = $.CGImageSourceCreateThumbnailAtIndex(source, index, $({
        kCGImageSourceCreateThumbnailFromImageAlways: true, kCGImageSourceCreateThumbnailWithTransform: true,
        kCGImageSourceThumbnailMaxPixelSize: Math.min(3072, Math.max(w, h)),
    }));
    if (!$.CGImageGetWidth(image)) throw new Error('decode_failed');
    // ImageIO may allocate an alpha channel for an opaque HEIC thumbnail.
    const sourceAlpha = ObjC.unwrap(info.objectForKey($('HasAlpha')));
    const alpha = sourceAlpha === true || sourceAlpha === 1 || (sourceAlpha == null &&
        ['public.png', 'org.webmproject.webp', 'public.tiff'].includes(type) && [1, 2, 3, 4].includes($.CGImageGetAlphaInfo(image)));
    const destination = $.CGImageDestinationCreateWithURL($.NSURL.fileURLWithPath($(args[1])),
        $(alpha ? 'public.png' : 'public.jpeg'), 1, null);
    // Writing the decoded frame with fresh properties omits the photograph's original EXIF/GPS.
    $.CGImageDestinationAddImage(destination, image, $({ kCGImageDestinationLossyCompressionQuality: 0.90 }));
    if (!$.CGImageDestinationFinalize(destination)) throw new Error('encode_failed');
    return alpha ? 'image/png' : 'image/jpeg';
}
