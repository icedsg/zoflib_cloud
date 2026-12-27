# Measured thumbnail sizes

Measured 2026-12-27 with [`tools/measure_thumbnails.py`](../tools/measure_thumbnails.py) (Pillow 11.1: orientation
applied, Lanczos down to a 400 px long side, baseline JPEG 4:2:0 with standard Huffman tables, no metadata). The
COM metadata segment of [thumbnails.md](thumbnails.md) adds about 60-130 bytes.

Samples: 21 free-licence photos from Wikimedia Commons featured pictures (3,000-3,840 px wide renditions, the size of
a phone or camera photo) and 10 video frames: 3 frames from the open film *Tears of Steel* (Blender Foundation,
CC BY 3.0; the 1 s frame is black) and 7 poster frames (1280 px) of freely licensed Commons videos. The poster frames
were already JPEG once, so real decoded frames can come out slightly larger.

## Summary (KiB, 1 KiB = 1024 bytes)

| Set | Count | JPEG q70 median / max | **JPEG q80 median / mean / max** | JPEG q85 median / max | WebP q75 median / max |
|---|---|---|---|---|---|
| Photos | 21 | 18.0 / 30.9 | **22.5 / 21.7 / 39.1** | 26.2 / 45.8 | 14.7 / 33.4 |
| Photos 4:3 to 3:2 only | 13 | | **25.5 / - / 39.1** | | |
| Video frames | 10 | 13.9 / 20.2 | **16.8 / 15.6 / 25.0** | 19.3 / 28.9 | 10.4 / 18.1 |

- At quality 80 no sample went over the 40 KiB target, and none came near the 96 KiB writer limit, so the lower
  quality steps are only for unusual pictures (heavy noise, fine texture).
- 10,000 photos take about 220 MB of thumbnails (mean 21.7 KiB); 10,000 videos about 160 MB.
- Panoramas come out smaller (a 400 px long side leaves few rows).
- WebP is about 30-35 % smaller but not every platform can write it without extra code, so version 1 uses JPEG
  (section 2 of the spec).
- A black frame is 1.7 KiB: the "nearly black" rule for video frames is worth having.

## Every sample

| Kind | Source | Licence | Source px | Thumbnail px | q70 | q80 | q85 | WebP q75 |
|---|---|---|---|---|---|---|---|---|
| photo | Esponja (Scalarispongia scalaris), Ċirkewwa, Malta, Malta, 2021-08-24, DD 31.jpg | CC BY-SA 4.0 | 3317x2211 | 400x267 | 30.9 | 39.1 | 45.8 | 33.4 |
| photo | Liospiriferina rostrata Noir.jpg | CC BY-SA 4.0 | 3840x3300 | 400x344 | 18.0 | 22.5 | 26.3 | 14.7 |
| photo | 01-พระที่นั่งคูหาคฤหาสน์.jpg | CC BY-SA 4.0 | 3840x2563 | 400x267 | 24.1 | 30.9 | 36.6 | 24.5 |
| photo | 1 pano cuiping yangshuo 2016.jpg | CC BY-SA 4.0 | 3840x1503 | 400x157 | 11.2 | 14.3 | 16.9 | 9.8 |
| photo | 20110419 Ani North Walls Turkey Panorama.jpg | CC BY-SA 3.0 | 3840x439 | 400x46 | 4.8 | 5.9 | 6.8 | 4.2 |
| photo | 2013 Cogden Bridge.jpg | CC BY-SA 3.0 | 3840x2160 | 400x225 | 18.5 | 23.5 | 27.8 | 17.4 |
| photo | 2013 Rainbow over Washfold.jpg | CC BY-SA 3.0 | 3840x1885 | 400x196 | 8.9 | 11.3 | 13.5 | 6.2 |
| photo | 2014 Track on Fremington Edge.jpg | CC BY-SA 3.0 | 3840x2880 | 400x300 | 22.7 | 28.8 | 33.9 | 21.0 |
| photo | 2014 Yorkshire Dales country road Swaledale Askrigg.jpg | CC BY-SA 3.0 | 3840x1738 | 400x181 | 13.6 | 17.2 | 20.5 | 12.6 |
| photo | 2015 Ribblehead Viaduct 1.jpg | CC BY-SA 3.0 | 3840x2560 | 400x267 | 18.8 | 23.6 | 27.9 | 16.1 |
| photo | 2015 Swaledale from Kisdon Hill.jpg | CC BY-SA 3.0 | 3840x2560 | 400x267 | 20.2 | 25.5 | 30.3 | 17.8 |
| photo | 2018 - Château fort de Lourdes.jpg | CC BY-SA 4.0 | 3840x1026 | 400x107 | 8.1 | 10.1 | 11.9 | 6.6 |
| photo | 2019 - Parc national des Pyrenees - Vallée de Gavarnie.jpg | CC BY-SA 4.0 | 3840x2560 | 400x267 | 24.2 | 30.7 | 36.2 | 23.6 |
| photo | 2019 - НПП Подільські Товтри - 02.jpg | CC BY-SA 4.0 | 3840x1443 | 400x150 | 9.4 | 11.9 | 14.1 | 7.5 |
| photo | 2015 Kłodzko, ul. Dusznicka, myjnia samochodowa 02.jpg | CC BY-SA 4.0 | 3840x2550 | 400x266 | 17.8 | 22.3 | 26.1 | 13.5 |
| photo | 20151030 Syrians and Iraq refugees arrive at Skala Sykamias Lesvos Greece 2.jpg | CC BY-SA 4.0 | 3840x2563 | 400x267 | 20.5 | 25.6 | 30.1 | 18.2 |
| photo | 20160805 - Inle Lake, Myanmar - 8453 DxO.jpg | CC BY-SA 4.0 | 3840x2543 | 400x265 | 18.1 | 22.5 | 26.2 | 14.9 |
| photo | 20160805 Inle Lake 7434.jpg | CC BY-SA 4.0 | 3099x2052 | 400x265 | 17.0 | 21.3 | 24.9 | 13.7 |
| photo | 20180602 FIFA Friendly Match Austria vs. Germany Rainer Pariasek 850 0540.jpg | CC BY-SA 4.0 | 3840x5760 | 267x400 | 11.3 | 14.4 | 16.8 | 7.0 |
| photo | 38. Ulica Festival - Voalá - Voalá Station, 20250704 2204 0891.jpg | CC BY 4.0 | 3536x5299 | 267x400 | 16.9 | 21.3 | 25.0 | 14.1 |
| photo | 39. Ulica - Circ Pistolet - The Itinerant, 20260704 1532 2545.jpg | CC BY 4.0 | 3840x2561 | 400x267 | 27.2 | 33.8 | 39.3 | 25.3 |
| video frame | Tears of Steel, Blender Foundation (frame at 1 s, black) | CC BY 3.0 | 1280x534 | 400x167 | 1.7 | 1.7 | 1.7 | 0.2 |
| video frame | Tears of Steel, Blender Foundation (frame at 40 s) | CC BY 3.0 | 1280x534 | 400x167 | 14.0 | 17.0 | 19.7 | 11.3 |
| video frame | Tears of Steel, Blender Foundation (frame at 75 s) | CC BY 3.0 | 1280x534 | 400x167 | 7.9 | 9.9 | 11.6 | 5.5 |
| video frame | Inauguration of the National Museum of the Philippines - Cebu – 28 July 2023.webm (poster frame) | Public domain | 1280x720 | 400x225 | 17.9 | 22.1 | 25.5 | 14.1 |
| video frame | Kin Wikipedia 25 30" Humanity 16x9 Caption.webm (poster frame) | CC BY-SA 4.0 | 1280x720 | 400x225 | 8.8 | 10.5 | 11.8 | 4.8 |
| video frame | Night landscape of Bhopal city.webm (poster frame) | CC BY-SA 4.0 | 1280x720 | 400x225 | 10.1 | 12.6 | 14.7 | 7.0 |
| video frame | WP25 Times Square billboard.webm (poster frame) | CC BY-SA 4.0 | 1280x1100 | 400x344 | 13.8 | 16.6 | 18.9 | 9.5 |
| video frame | West Eugene Wetlands (25164242254).webm (poster frame) | Public domain | 1280x720 | 400x225 | 18.5 | 23.0 | 26.7 | 16.5 |
| video frame | West Eugene Wetlands (25168084483).webm (poster frame) | Public domain | 1280x720 | 400x225 | 14.4 | 18.1 | 21.2 | 11.7 |
| video frame | West Eugene Wetlands (25168097783).webm (poster frame) | Public domain | 1280x720 | 400x225 | 20.2 | 25.0 | 28.9 | 18.1 |
