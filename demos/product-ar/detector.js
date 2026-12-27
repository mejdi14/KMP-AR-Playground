// Juan Mellado's js-aruco (MIT). Classic worker keeps its globals off the page.
const source = 'https://cdn.jsdelivr.net/gh/jcmellado/js-aruco@2203d4b5efb601c39054a341bf04702409699383/src/';
importScripts(source + 'cv.js', source + 'aruco.js');
const detector = new AR.Detector();

self.onmessage = ({ data: { frame, revision } }) => {
  const markers = detector.detect(frame);
  self.postMessage({ markers, revision });
};
