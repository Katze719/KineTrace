//! Reusable Vulkan resources. The fence covers uploads, compute, copy and readback.
use anyhow::{Context, Result, ensure};
use wgpu::{Buffer, BufferUsages as Usage, Device, Queue};

pub struct Gpu {
    device: Device,
    queue: Queue,
    pipeline: wgpu::ComputePipeline,
    group: wgpu::BindGroup,
    config: Buffer,
    current: Buffer,
    previous: Buffer,
    output: Buffer,
    readback: Buffer,
    size: [u32; 2],
    crop: [u32; 2],
}

impl Gpu {
    pub fn new(size: [u32; 2], crop: [u32; 2]) -> Result<Self> {
        let instance = wgpu::Instance::new(&wgpu::InstanceDescriptor {
            backends: wgpu::Backends::VULKAN,
            ..Default::default()
        });
        let adapter =
            pollster::block_on(instance.request_adapter(&wgpu::RequestAdapterOptions::default()))
                .context("Vulkan adapter unavailable")?;
        let info = adapter.get_info();
        eprintln!("Vulkan: {} ({:?})", info.name, info.device_type);
        let (device, queue) =
            pollster::block_on(adapter.request_device(&wgpu::DeviceDescriptor::default(), None))?;
        let shader = device.create_shader_module(wgpu::ShaderModuleDescriptor {
            label: Some("Y crop / diff"),
            source: wgpu::ShaderSource::Wgsl(include_str!("compute.wgsl").into()),
        });
        let pipeline = device.create_compute_pipeline(&wgpu::ComputePipelineDescriptor {
            label: None,
            layout: None,
            module: &shader,
            entry_point: Some("main"),
            compilation_options: Default::default(),
            cache: None,
        });
        let bytes = u64::from(size[0]) * u64::from(size[1]);
        let out_bytes = u64::from(crop[0]) * u64::from(crop[1]);
        ensure!(
            bytes % 4 == 0
                && bytes <= device.limits().max_storage_buffer_binding_size as u64
                && out_bytes.div_ceil(256) <= 65535,
            "expected aligned source and crop up to 16 MP"
        );
        let buffer = |n, usage| {
            device.create_buffer(&wgpu::BufferDescriptor {
                label: None,
                size: n,
                usage,
                mapped_at_creation: false,
            })
        };
        let config = buffer(32, Usage::UNIFORM | Usage::COPY_DST);
        let current = buffer(bytes, Usage::STORAGE | Usage::COPY_DST);
        let previous = buffer(bytes, Usage::STORAGE | Usage::COPY_DST);
        let output = buffer(out_bytes, Usage::STORAGE | Usage::COPY_SRC);
        let readback = buffer(out_bytes, Usage::COPY_DST | Usage::MAP_READ);
        let entries = [&config, &current, &previous, &output]
            .into_iter()
            .enumerate()
            .map(|(i, b)| wgpu::BindGroupEntry {
                binding: i as u32,
                resource: b.as_entire_binding(),
            })
            .collect::<Vec<_>>();
        let group = device.create_bind_group(&wgpu::BindGroupDescriptor {
            label: None,
            layout: &pipeline.get_bind_group_layout(0),
            entries: &entries,
        });
        Ok(Self {
            device,
            queue,
            pipeline,
            group,
            config,
            current,
            previous,
            output,
            readback,
            size,
            crop,
        })
    }

    pub fn process(
        &mut self,
        frame: &[u8],
        prior: &[u8],
        xy: [u32; 2],
        threshold: Option<u8>,
        out: &mut [u8],
    ) -> Result<()> {
        let [w, h] = self.crop;
        let params = [
            self.size[0],
            xy[0],
            xy[1],
            w,
            h,
            threshold.unwrap_or(0) as u32,
            threshold.is_some() as u32,
            0,
        ]
        .map(u32::to_le_bytes);
        self.queue
            .write_buffer(&self.config, 0, params.as_flattened());
        self.queue.write_buffer(&self.current, 0, frame);
        if threshold.is_some() {
            self.queue.write_buffer(&self.previous, 0, prior);
        }
        let mut commands = self.device.create_command_encoder(&Default::default());
        {
            let mut pass = commands.begin_compute_pass(&Default::default());
            pass.set_pipeline(&self.pipeline);
            pass.set_bind_group(0, &self.group, &[]);
            pass.dispatch_workgroups((w * h).div_ceil(256), 1, 1);
        }
        commands.copy_buffer_to_buffer(&self.output, 0, &self.readback, 0, u64::from(w * h));
        let fence = self.queue.submit([commands.finish()]);
        let slice = self.readback.slice(..);
        let (notify, done) = std::sync::mpsc::sync_channel(1);
        slice.map_async(wgpu::MapMode::Read, move |r| {
            let _ = notify.send(r);
        });
        self.device
            .poll(wgpu::Maintain::WaitForSubmissionIndex(fence))
            .panic_on_timeout();
        done.recv()??;
        out.copy_from_slice(&slice.get_mapped_range());
        self.readback.unmap();
        Ok(())
    }
}
