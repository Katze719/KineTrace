// One invocation writes four adjacent Y pixels. The sources are tightly packed bytes.
struct Window {
  stride: u32, x: u32, y: u32, width: u32,
  height: u32, cutoff: u32, difference: u32, pad: u32
}
@group(0) @binding(0) var<uniform> cfg: Window;
@group(0) @binding(1) var<storage, read> current: array<u32>;
@group(0) @binding(2) var<storage, read> previous: array<u32>;
@group(0) @binding(3) var<storage, read_write> output: array<u32>;

@compute @workgroup_size(64)
fn main(@builtin(global_invocation_id) id: vec3<u32>) {
    let count = cfg.width * cfg.height;
    if (id.x*4u >= count) {return;}
    var word = 0u;
    for (var k = 0u; k<4u; k++) {
        let n = id.x*4u + k;
        if (n >= count) {break;}
        let i = (cfg.y+n/cfg.width)*cfg.stride + cfg.x+n%cfg.width;
        let shift = (i%4u)*8u;
        var y = (current[i/4u]>>shift)&255u;
        if (cfg.difference!=0u) {
            let other = (previous[i/4u]>>shift)&255u;
            y = select(0u,255u,max(y,other)-min(y,other)>cfg.cutoff);
        }
        word |= (y << (8u*k));
    }
    output[id.x] = word;
}
