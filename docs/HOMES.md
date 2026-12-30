# Custom homes

A home replaces the surroundings of the VR menus. It is either a 3D model that you can walk around in, or just a picture all
around you, which costs a slow phone much less. Choose one under **Settings > Background > Choose home**.

Status: implemented, with unit tests, and the reader was tried with a home made by the Quest community. Not run on a phone yet.

## What can be opened

| File | What it is |
| --- | --- |
| `.oclhome` or `.zip` with a `home.json` | A home in this app's format, below |
| `scene.zip` | A Meta Quest home: `_WORLD_MODEL.gltf.ovrscene` and `_BACKGROUND_LOOP.ogg` |
| `.ovrscene`, or a Quest home's `.apk` | The same, from inside or outside of that archive |
| `.glb`, or a `.zip` with a `.gltf` | Any glTF 2.0 model |

A Quest home only opens if it has a `_WORLD_MODEL.gltf.ovrscene`. Quest software got a rebuilt home in version 81, and its files were not tried.
Meta's own homes belong to Meta: do not pass them on.

## The format

A zip archive, with the ending `.oclhome` so that it is easy to find. `home.json` says what is in it:

```json
{
  "home": 1,
  "name": "Forest cabin",
  "model": "cabin.glb",
  "sky": "sky.jpg",
  "sound": "wind.ogg",
  "start": [0, 0, 2],
  "turn": 0,
  "eyes": 1.6,
  "floor": ["Ground", "Porch"],
  "hidden": []
}
```

| Key | Meaning |
| --- | --- |
| `home` | Version of the format. Required, and always 1 for now |
| `name` | Shown when it opens |
| `model` | A `.glb` or `.gltf` file. Without one, the home is only the picture |
| `sky` | A 360 JPG picture, twice as wide as high. Its middle is ahead. A home needs a model, a sky, or both |
| `sound` | An OGG or MP3 file, repeated forever. It is played instead of the usual sound |
| `start` | Where your feet are at first: right, up, back, in meters. Without it, the floor at the middle of the model |
| `turn` | Degrees to the right that you face at first. 0 is the model's front, which is -z in glTF and +y in Blender |
| `eyes` | Height of your eyes above the floor in meters, 1.6 without it |
| `floor` | Names of the nodes (Blender: objects) you may teleport to, with everything below them. Without it, everything level |
| `hidden` | Names of nodes that are not drawn, such as a simple floor under a detailed one |

For a home that is only a picture, this is enough:

```json
{ "home": 1, "name": "Beach", "sky": "beach.jpg", "sound": "waves.mp3" }
```

## Models

- **Works:** triangles, base color, pictures (JPG, PNG and KTX version 1), vertex colors, `alphaMode`, `doubleSided`, unlit
  materials, texture transforms, and animations that move, turn or scale nodes. All animations run at once, over and over.
- **Does not work:** Draco, Meshopt, KTX 2 and WebP (export without them), sparse accessors, bones (shown at rest), shape keys, normal,
  roughness and metal maps, lamps and cameras.
- **Light:** bake it into the picture, and use that as emission or an unlit material. Everything else gets a
  simple light from above.
- **Compressed pictures** save much memory: KTX 1 with ASTC, as Quest homes have, or ETC2. A phone whose graphics chip does not know the
  format shows them white, with a message. JPG and PNG are shrunk to 2048 pixels, or to 1024 if there are more than 8.
- **Size:** 1.5 million corners at most. For a phone like the Galaxy Note 4, stay well below 100,000 triangles and about 50 materials and
  objects. This is a guess, not measured. Split large things: what is out of view is not drawn.

## Moving around

With the ray of a right Joy-Con showing, push its stick up, point at the floor, and let go to teleport. Push it sideways to
turn by 45 degrees. A red beam means that you cannot stand there: it is too steep, too low, not a floor, or nothing. Glass and leaves do
not stop the beam. Without a ray, or while pointing at a web page, an app window or a slider, the stick does what it always does.

## Checking a home without a phone

From `android/`, this reads a home and writes its geometry and pictures to a folder:

```bash
HOME_IN=/path/scene.zip HOME_OUT=/tmp/home ./gradlew testDebugUnitTest --tests '*HomeTest.realHome' -i --rerun
```
